package dev.evilkt.kdart.kernel

import com.google.gson.GsonBuilder
import dev.evilkt.kmr.compiler.ModuleState
import dev.evilkt.kdart.kernel.Kind.*
import java.io.File

private fun File.writeJson(data: Any) =
    writeText(GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create().toJson(data) + "\n")

internal fun prepareKernel(dir: File, ir: Json? = null, session: KernelSession? = null): Program {
    val plan = Program(dir, ir ?: readJson(dir.resolve("kernel.json")), session)
    dir.resolve("dependencies.json").writeJson(plan.targets())
    return plan
}

internal class KernelSession {
    var stock = false
    var host: KernelReader? = null
    var previousIr: Json? = null
    var previousState: ModuleState<IrFragment>? = null
    var imports = emptyMap<String, Imports>()
    var verified: VerifiedHost? = null

    fun reset() {
        stock = false
        host = null
        previousIr = null
        previousState = null
        imports = emptyMap()
        verified = null
    }
}

/**
 * All user library declarations and bodies are built on the JVM. Only genuine Dart packages and reverse callers are
 * passed to the SDK front end.
 */
internal class KernelCompiler(
    private val dir: File,
    val program: Program = Program(dir),
    private val session: KernelSession? = null
) {
    private val sdk = program.sdk
    private val mainFile = dir.resolve("app.dill")
    private val module = dir.resolve("module.dill")
    // The CFE requires a root even when only --source dependencies are
    // requested. Supply it in a separate binary; never blend it into app.dill.
    private val seedUri = Ref(program.prefix + "kdart_platform.dart")
    private val reportFile = dir.resolve("kernel-report.json")

    private fun read(file: File): KernelReader =
        KernelReader(file).also {
            require(it.sdk == sdk.take(10) || it.sdk == "0000000000") { "Kernel SDK ${it.sdk} does not match $sdk" }
            require(it.problems.isEmpty()) { "${file.name} contains compilation errors: ${it.problems.first()}" }
        }

    private fun prepareHost(hostFile: File, platform: File): KernelReader {
        val incoming = read(hostFile)
        val owned = program.activeUnits.map { Ref(program.uri(it)) }.toSet()
        val bootstrap = setOf(seedUri, Ref(program.prefix + "kdart_dependencies.dart"))
        val platformGraph =
            if (hostFile.canonicalFile == platform.canonicalFile) incoming
            else {
                // The VM excludes --import-dill and the platform libraries. The
                // JS CFE returns its entire optimized platform. Keep real SDK and
                // user libraries, never the compiler roots or a binary prototype.
                val shadows = incoming.libraries.keys.intersect(owned)
                require(shadows.isEmpty() || program.web && program.target.flag("cyclic")) {
                    "Dart and Kotlin library names collide: $shadows"
                }
                if (program.target.flag("cyclic"))
                    bindForwardReferences(incoming, readJson(dir.resolve("imports.json")))
                val base = if (program.web) null else read(platform)
                val keep =
                    incoming.libraries.keys.filterNot {
                        it in bootstrap || it in owned || base?.libraries?.containsKey(it) == true
                    }
                val sources =
                    incoming.sources.indices
                        .filterNot { incoming.sources[it].startsWith("org-dartlang-kdart:") }
                        .map(incoming::source)
                KernelReader(KernelWriter(sdk, base).encode(keep.map(incoming::load), sources, null), sdk)
            }
        return program.binary.link(platformGraph)
    }

    fun emit(
        hostFile: File, platform: File, incremental: Boolean = false,
        root: File? = null, output: File? = null, delta: Boolean = false
    ) {
        val cache = if (incremental) IncrementalKernel(program, session) else null
        val previous = cache != null && hostFile.canonicalFile == dir.resolve("previous/base.dill").canonicalFile
        val direct = output != null || delta
        if (direct) require((root != null || delta) && session != null && program.target.flag("kotlinMain") && !program.web)
        val stock = hostFile.canonicalFile == platform.canonicalFile
        val reusable = direct && session?.host != null &&
            (previous || stock && session.stock && program.binary.uris.isEmpty())
        val host = when {
            reusable -> requireNotNull(session?.host)
            previous -> requireNotNull(cache).host(rebase = !direct)
            else -> prepareHost(hostFile, platform)
        }
        val cacheBase = hostFile.canonicalFile != platform.canonicalFile && !program.target.flag("cyclic")
        val world = World(program, host)
        cache?.prepare(world, cacheBase && !delta, previous && direct, reusable)
        session?.stock = stock
        session?.host = host.takeIf { direct && (cacheBase || stock && program.binary.uris.isEmpty()) }
        world.build(cache)
        val libraries = world.libraries.values.toList()
        val entry = libraries.flatMap { it.nodes("procedures") }.singleOrNull { it.name == "main" }?.ref()
        if (program.target.flag("kotlinMain")) require(entry != null) { "No Kotlin entry found" }
        val pool = KernelWriter(sdk).writeModule(module, libraries, world.sources, entry)
        cache?.finish(world, pool)
        val directlyWritten = if (output != null) {
            val original = if (previous) requireNotNull(cache).originalRoot() else dir
            val workspace = if (dir == root) original else original.parentFile
            val replacements = stableUris(host, workspace)
            KernelWriter(sdk, host).writePortable(requireNotNull(output), libraries, world.sources, entry, replacements)
        } else false
        if (!directlyWritten && !delta) KernelWriter(sdk, host).write(mainFile, libraries, world.sources, entry)
        val binary = read(module)
        binary.validate()
        val counts = world.implemented.values.groupingBy { it.file.name }.eachCount()
        val classes = libraries.flatMap { it.nodes("classes") }
        val constructors = classes.flatMap { it.nodes("constructors") }
        check(constructors.all { it.string("uri").endsWith(".kt") }) {
            "Foreign declaration in Kotlin constructor table"
        }
        val report =
            linkedMapOf(
                "schema" to 2,
                "backend" to "kernel",
                "writer" to "kotlin",
                "binaryFormat" to Kind.VERSION,
                "sdk" to sdk,
                "files" to program.files.map { it.name },
                "active" to program.activeFiles.map { it.name },
                "bodies" to world.implemented.size,
                "byFile" to counts,
                "emittedDartBodies" to world.implemented.values.count { it.file.name.endsWith(".dart") },
                "binaryImports" to program.binary.uris,
                "classes" to classes.size,
                "constructors" to constructors.size,
                "libraries" to world.libraries.mapValues { it.value.ref().name },
                "jsInterop" to world.js.values.toList(),
                "inactiveUnits" to program.units.keys.filterNot { it in program.activeUnits },
                "calls" to world.calls,
                "verified" to true)
        if (delta) {
            val verified = session?.verified?.takeIf { it.base === host } ?: VerifiedHost(host)
            dir.resolve("inspection.json").writeJson(inspectApplication(dir, binary, verified))
            session?.verified = verified
            val units = requireNotNull(cache).changedUnits()
            val selected = world.libraries.filterKeys { it in units }
            val ids = selected.values.map { it.ref() }
            val sources = world.sources.filter { source -> selected.keys.any { program.uri(it) == source.importUri } }
            val file = dir.resolve("delta.dill")
            // The VM uses the entry reference to retain the isolate's root library,
            // even when that library is not one of the replacements.
            KernelWriter(sdk).write(file, selected.values.toList(), sources, entry)
            val update = read(file)
            update.validate()
            require(update.libraries.keys.toList() == ids) { "Incomplete library delta" }
            report["deltaLibraries"] = ids.map { it.name }
        }
        session?.previousIr = program.data
        session?.previousState = cache?.snapshot
        reportFile.writeJson(report)
        if (output != null) {
            if (directlyWritten) {
                val verified = session?.verified?.takeIf { it.base === host } ?: VerifiedHost(host)
                inspect(output, verified)
                session?.verified = verified
            } else {
                val original = if (previous) requireNotNull(cache).originalRoot() else dir
                publish(if (dir == root) original else original.parentFile, output)
            }
        }
    }

    /**
     * Compile a binary import surface for Dart libraries that call back into Kotlin during their own compilation. No
     * implementation from this surface is published. The caller and final definitions share canonical references.
     */
    fun signatures(hostFile: File) {
        val host = read(hostFile)
        val world = World(program, host)
        val declarations = if (program.target.flag("cyclic")) world.importSurface() else emptyList()
        val function = function(emptyList(), emptyList(), 0, voidType, false, -1, -1)
        function["body"] = Node(EmptyStatement)
        val entry = seedUri.member("methods", "main")
        val main =
            node(
                Procedure,
                "name" to DartName("main"),
                "ref" to entry,
                "flags" to (Method.STATIC or Method.SYNTHETIC),
                "uri" to seedUri.name,
                "function" to function)
        val root =
            node(
                Library,
                "ref" to seedUri,
                "uri" to seedUri.name,
                "major" to 3,
                "minor" to 13,
                "flags" to 4,
                "procedures" to listOf(main),
                "dependencies" to listOf(node(Dependency, "target" to core)))
        val libraries = declarations + root
        dir.resolve("imports.json").writeJson(world.imports)
        val writer = KernelWriter(sdk, if (program.web) host else null)
        writer.write(dir.resolve("imports.dill"), libraries, world.sources, entry)
    }

    private fun bindForwardReferences(host: KernelReader, forward: Json): Boolean {
        if (forward.size() == 0) return false
        val scope = KernelScope(host)
        var changed = false
        for (id in host.libraries.keys) {
            if (!id.name.startsWith(program.prefix) || id.name.endsWith(".g.dart")) continue
            val lib = host.load(id)
            lib.visit { call ->
                val ref = call["target"] as? Ref ?: return@visit
                val expected = forward.strings(ref.toString())
                if (expected.isEmpty()) return@visit
                require(call.kind == StaticInvocation) {
                    "Explicit function signature required for a cyclic tear-off of $ref"
                }
                val arguments = call.child("args")
                val actual = arguments.arguments
                require(expected.size == actual.size) { "Missing cyclic type arguments for $ref" }
                for ((index, type) in expected.withIndex()) {
                    if (type.isEmpty()) continue // A declared type argument remains in the final signature.
                    val parts = type.split('.')
                    val target = scope.klass(Ref(program.prefix + parts[1] + ".dart"), parts.last())
                    require(
                        actual[index].isInterface &&
                            actual[index].ref() == target.ref() &&
                            actual[index].nullability == NON_NULL) {
                            val file = lib.string("uri")
                            val source = host.source(host.sources.indexOf(file))
                            val position = call.int("at").coerceAtLeast(0)
                            val line = source.lines.indexOfLast { it <= position }
                            val column = position - (source.lines.getOrNull(line) ?: 0) + 1
                            "${file.substringAfterLast('/')}:${line+1}:$column " +
                                "Cyclic call to ${ref.name} requires ${target.ref()}, inferred ${actual[index]}"
                        }
                }
                arguments["types"] = actual.take(expected.takeWhile { it.isEmpty() }.size)
                changed = true
            }
        }
        return changed
    }

    /**
     * The CFE emits only new Dart units when importing the application. Rebind these via their canonical names,
     * preserving the original graph.
     */
    fun merge(callerFile: File) {
        val caller = read(callerFile)
        require(caller.main != null) { "Dart entry has no main()" }
        if (program.web) {
            // dart2js emits a complete component including the custom platform.
            require(program.activeUnits.all { Ref(program.uri(it)) in caller.libraries }) {
                "Missing Kotlin library in JS component"
            }
            // dart2js treats its platform as SDK code and drops its source
            // bytes. Reattach only source records from the original binary.
            // Keep the actual compiler-produced library bytes and entry.
            val input = read(mainFile)
            val sources =
                input.sources.indices.filter { input.sources[it].startsWith("org-dartlang-kdart:") }.map(input::source)
            KernelWriter(sdk, caller).write(mainFile, emptyList(), sources, caller.main)
        } else {
            val host = read(mainFile)
            val extra = caller.libraries.keys.filterNot { it in host.libraries }
            require(caller.main.library in extra) { "Entry was shadowed by a binary dependency" }
            val libraries = extra.map(caller::load)
            val sources = caller.sources.indices.map(caller::source)
            KernelWriter(sdk, host).write(mainFile, libraries, sources, caller.main)
        }
    }

    /**
     * SDK assembly uses physical file URIs in depfiles. A published component has no dependency on that workspace. Only
     * remap files actually staged under this compilation root, including Flutter's hash-named web launcher.
     */
    private fun stableUris(application: KernelReader, root: File): Map<String, String> {
        val from = root.absoluteFile.toPath().normalize().toUri().toASCIIString().trimEnd('/') + "/"
        val stable = "org-dartlang-kdart:/${program.name}/dart/"
        val launcher = Regex("^\\.dart_tool/flutter_build/[a-f0-9]+/")
        return application.sources
                .filter { it.startsWith(from) }
                .associateWith { source ->
                    val relative = source.removePrefix(from).replaceFirst(launcher, ".dart_tool/flutter_build/")
                    stable + relative
                }
    }

    fun publish(root: File, output: File, snapshot: File? = null) {
        val input = snapshot ?: mainFile
        val application = read(input)
        val table = stableUris(application, root)
        if (table.isEmpty()) input.copyTo(output, overwrite = true)
        else output.writeBytes(KernelWriter(sdk, application).relocate(table))
        if (snapshot == null) inspect(output)
    }

    /**
     * Recover calls from actual Kernel targets, including calls in a part and prefix-qualified Kotlin imports with no
     * physical Dart source.
     */
    fun inspect(file: File = mainFile, verified: VerifiedHost? = null) {
        val app = if (verified == null) read(file) else KernelReader(file.readBytes(), sdk, verified.base)
        require(app.problems.isEmpty()) { "Invalid published Kernel component" }
        if (session != null) {
            require(app.sdk == sdk.take(10))
            dir.resolve("inspection.json").writeJson(inspectApplication(dir, app, verified))
        }
        require(app.main != null) { "No executable Kernel entry" }
        val input = program.activeFiles.associateBy { it.uri }
        val targets = program.activeUnits.map { program.uri(it) }.toSet()
        val graph = KernelScope(app)
        val refs = mutableListOf<Map<String, Any>>()
        val sourceTables = app.sources.withIndex().associate { it.value to it.index }
        val byFile = linkedMapOf<String, Int>()
        for ((uri, file) in input) {
            val index = sourceTables[uri] ?: error("Kotlin source not embedded: ${file.name}")
            require(app.source(index).bytes.contentEquals(file.text.encodeToByteArray())) {
                "Wrong Kotlin source in component for ${file.name}"
            }
        }
        for (id in app.libraries.keys) {
            if (id.name !in targets && !id.name.startsWith(program.prefix) && app.main.library != id) continue
            val lib = app.load(id)
            for (owner in listOf(lib) + lib.nodes("classes")) {
                for (m in owner.nodes("fields") + owner.nodes("procedures") + owner.nodes("constructors")) {
                    val uri = m.string("uri")
                    val file = input[uri]
                    if (file != null) {
                        if (m.kind == Procedure && m.flag(Method.EXTERNAL)) error("Unlinked Kotlin member ${m.ref()}")
                        if (m.isImplementation()) byFile[file.name] = 1 + (byFile[file.name] ?: 0)
                    } else if (id.name !in targets) {
                        m.visit { n ->
                            if (n.kind == StaticInvocation || n.kind == StaticGet || n.kind == StaticTearOff) {
                                val target = n.ref("target")
                                if (target.library.name in targets) {
                                    val definition = graph.resolve(target)
                                    val source = input[definition.string("uri")] ?: return@visit
                                    val start = definition.int("start", definition.int("at", -1))
                                    val end = definition.int("end", -1) + 1
                                    val offset = n.int("at", -1)
                                    if (offset < 0 || start < 0 || end <= start) return@visit
                                    // An executable under tool/ is outside the staged lib/ root.
                                    // Keep its project-relative name distinct from a part or library.
                                    val from =
                                        if (id == app.main.library &&
                                            uri == lib.string("uri") &&
                                            program.target.flag("alternate"))
                                            program.target.text("entry").removePrefix("../")
                                        else uri.substringAfterLast('/')
                                    refs.add(
                                        mapOf(
                                            "from" to from,
                                            "to" to target.library.name.substringAfterLast('/'),
                                            "name" to target.name,
                                            "offset" to offset,
                                            "declaration" to
                                                mapOf("path" to source.name, "start" to start, "end" to end)))
                                }
                            }
                        }
                    }
                }
            }
        }
        val report = readJson(reportFile)
        require(report.child("byFile").entrySet().associate { it.key to it.value.asInt } == byFile) {
            "Kotlin readback mismatch: $byFile"
        }
        dir.resolve("readback.json")
            .writeJson(mapOf("byFile" to byFile, "calls" to refs.distinct(), "entry" to app.main.toString()))
    }
}
