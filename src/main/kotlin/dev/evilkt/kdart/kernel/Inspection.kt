package dev.evilkt.kdart.kernel

import com.google.gson.GsonBuilder
import dev.evilkt.kdart.kernel.Kind.*
import java.io.File

private fun belongsTo(uri: String, module: String?) = module == null || uri.startsWith("org-dartlang-kdart:/$module/")

private fun kotlinSource(uri: String) = uri.startsWith("org-dartlang-kdart:/") && uri.endsWith(".kt")

internal fun Node.members() = nodes("fields") + nodes("procedures") + nodes("constructors")

private fun Node.allMembers(): Sequence<Node> = sequence {
    yieldAll(members())
    for (c in nodes("classes")) yieldAll(c.members())
}

internal fun Node.isImplementation() =
    when (kind) {
        Field -> flag(Storage.STATIC) && !flag(Storage.CONST)
        Constructor -> function.opt("body")?.kind == Block
        Procedure -> !flag(Method.SYNTHETIC) && !flag(Method.ABSTRACT)
        else -> false
    }

private fun Node.countImplementations(): Map<String, Int> =
    allMembers()
        .filter { kotlinSource(it.string("uri")) && it.isImplementation() }
        .groupingBy { it.string("uri").substringAfterLast('/') }
        .eachCount()

/**
 * The Flutter tester can concatenate many partial component files. Count only the actual Kotlin libraries selected by the
 * test's import graph.
 */
private fun testBodies(file: File, revision: String, module: String?): Map<String, Int> {
    val loaded = mutableMapOf<Ref, Map<String, Int>>()
    for (part in KernelReader.components(file, revision)) {
        for (id in part.libraries.keys) {
            if (!kotlinSource(part.fileUri(id)) || !belongsTo(part.fileUri(id), module)) continue
            loaded[id] = part.load(id).countImplementations()
        }
    }
    return loaded.values.flatMap { it.entries }.associate { it.key to it.value }
}

private fun aotBodies(file: File, revision: String, module: String?): Map<String, Any> {
    val app = KernelReader(file, revision)
    val files = sortedSetOf<String>()
    var total = 0
    for (id in app.libraries.keys) for (m in app.load(id).allMembers()) {
        val path = m.string("uri")
        if (kotlinSource(path) && belongsTo(path, module) && (m.kind == Field || m.function.opt("body") != null)) {
            files.add(path.substringAfterLast('/'))
            total++
        }
    }
    check(total > 0 && app.main != null) { "Missing Kotlin implementation or AOT entry" }
    return mapOf("files" to files, "members" to total)
}

/**
 * Cache only targets decoded by the independent reader. The compiler's declaration
 * table and mutable World are never visible here. A new host starts a fresh cache.
 */
internal class VerifiedHost(val base: KernelReader) {
    val targets = mutableMapOf<Ref, Node>()

    // A module-only update has no SDK libraries of its own. Resolve new import
    // targets against the separately indexed dependency component.
    val external by lazy { KernelScope(KernelReader(base.bytes, base.sdk)) }
}

private class InspectionScope(app: KernelReader, private val verified: VerifiedHost?) {
    private val graph = KernelScope(app)
    private val partial = verified != null && app.prefix == null

    init {
        if (partial) require(app.libraries.keys.none { it in requireNotNull(verified).base.libraries })
        else require(verified == null || verified.base === app.prefix)
    }

    fun lookup(ref: Ref): Node? =
        if (verified != null && ref.library in verified.base.libraries)
            verified.targets.getOrPut(ref) { (if (partial) verified.external else graph).resolve(ref) }
        else graph.lookup(ref)

    fun resolve(ref: Ref): Node = lookup(ref) ?: error("Unbound Kernel name $ref")
}

private fun Node.verifyTree(file: String, length: Int, graph: InspectionScope, level: Int = 0) {
    val parameters = level + parameters.size
    if (kind == TypeParameterType) require(int("index") < parameters) { "Unbound type parameter in $file" }
    for (field in kind.fields) {
        val item = data[field.index] ?: continue
        if (field.type == "o") {
            val offset = item as Int
            require(offset in -1..length) { "Bad $kind.${field.name} offset $offset in $file ($length)" }
        }
        if (item is Ref) {
            check(graph.lookup(item) != null) { "Unbound Kernel reference $item in $file" }
        }
    }
    if (kind == Arguments || kind == FunctionNode || kind == FunctionType) {
        require(int("count") == positional.size + named.size) { "Bad argument count in $file" }
        require(int("required") <= positional.size) { "Bad required parameter count in $file" }
        require(named.map { it.name }.toSet().size == named.size) { "Duplicate named argument in $file" }
    }
    if (kind == InterfaceType || kind == SimpleInterfaceType || kind == ExtensionType) {
        val clazz = graph.resolve(ref())
        require(clazz.parameters.size == arguments.size) { "Wrong number of type arguments for ${ref()}" }
    }
    if (kind == Procedure) {
        require(!flag(Method.EXTERNAL) && (flag(Method.ABSTRACT) || function.opt("body") != null)) {
            "Unlinked Kotlin procedure ${ref()}"
        }
    }
    if (kind == Constructor) {
        require(function.opt("body") != null && !flag(2)) { "Unlinked constructor ${ref()}" }
    }
    if (kind == InstanceInvocation ||
        kind == StaticInvocation ||
        kind == ConstructorInvocation ||
        kind == FunctionInvocation ||
        kind == SuperMethodInvocation ||
        kind == SuperInitializer) {
        val target = if (kind == FunctionInvocation) opt("functionType") else graph.resolve(ref("target")).opt("function")
        if (target != null && target.kind != DynamicType) {
            val a = child("args")
            val arity =
                if (kind == ConstructorInvocation) {
                    val parent = ref("target").parent!!
                    val location = if (parent.name == "@constructors") parent else parent.parent!!
                    graph.resolve(location.parent!!).parameters.size
                } else target.parameters.size
            require(a.arguments.size == arity) {
                "Invalid ${this["target"]} type arguments in $file at ${int("at")}: ${a.arguments.size}, expected $arity"
            }
            val required = if (target.kind == SimpleFunctionType) target.positional.size else target.int("required")
            require(a.positional.size in required..target.positional.size) {
                "Invalid ${this["target"]} arguments in $file at ${int("at")}: ${a.positional.size} positional, expected $required..${target.positional.size}"
            }
            val keys = a.named.map { it.name }
            require(
                keys.all { key -> target.named.any { it.name == key } } &&
                    target.named.none { it.flag(if (it.kind == NamedType) 1 else Param.REQUIRED) && it.name !in keys }) {
                    "Invalid named arguments $keys for ${this["target"]} in $file at ${int("at")}"
                }
        }
    }
    forEachChild { it.verifyTree(file, length, graph, parameters) }
}

internal fun inspectApplication(dir: File, file: File, revision: String) =
    inspectApplication(dir, KernelReader(file, revision))

/** This graph is always decoded from the finished file, never shared with the emitter. */
internal fun inspectApplication(dir: File, app: KernelReader, verified: VerifiedHost? = null): Map<String, Any> {
    val graph = InspectionScope(app, verified)
    val module = dir.resolve("kmr.json").takeIf { it.isFile }?.let { readJson(it).name }
    val owned = app.libraries.keys.filter { kotlinSource(app.fileUri(it)) && belongsTo(app.fileUri(it), module) }
    val byFile = linkedMapOf<String, Int>()
    val sourceIndex = app.sources.withIndex().associate { it.value to it.index }
    val lengths = mutableMapOf<String, Int>()
    var classes = 0
    var constructors = 0
    fun length(uri: String): Int =
        lengths.getOrPut(uri) {
            val path = uri.substringAfterLast('/')
            require(path.matches(Regex("[a-zA-Z][a-zA-Z0-9_]*\\.kt"))) { "Invalid Kotlin source $uri" }
            val source = dir.resolve(path).readText().replace("\r\n", "\n")
            val index = sourceIndex[uri] ?: error("Missing source $uri")
            require(app.source(index).bytes.contentEquals(source.encodeToByteArray())) {
                "Wrong Kotlin source in component for $path"
            }
            source.length
        }
    for (id in owned) {
        val lib = app.load(id)
        for (c in lib.nodes("classes")) {
            require(kotlinSource(c.string("uri"))) { "Foreign class in Kotlin library $id" }
            classes++
            constructors += c.nodes("constructors").size
        }
        for (owner in listOf(lib) + lib.nodes("classes")) {
            for (member in owner.members()) {
                val uri = member.string("uri")
                if (!kotlinSource(uri)) {
                    require(owner.kind == Class && owner.flag(4) && member.kind != Constructor) {
                        "Foreign implementation ${member.ref()} in Kotlin library"
                    }
                    continue
                }
                member.verifyTree(uri, length(uri), graph, owner.parameters.size)
                val path = uri.substringAfterLast('/')
                if (member.isImplementation()) byFile[path] = (byFile[path] ?: 0) + 1
            }
        }
    }
    val main = app.main ?: error("Missing Kernel entry")
    require(owned.isNotEmpty() && graph.resolve(main).kind == Procedure) { "Invalid Kernel entry" }
    return mapOf(
        "byFile" to byFile,
        "bodies" to byFile.values.sum(),
        "classes" to classes,
        "constructors" to constructors,
        "libraries" to owned.size,
        "entry" to graph.resolve(main).string("uri").substringAfterLast('/'))
}

private fun Node.tree(max: Int): Any {
    if (max == 0) return toString()
    val out = linkedMapOf<String, Any>("node" to kind.name)
    for (f in kind.fields) {
        val entry = data[f.index] ?: continue
        fun show(v: Any): Any =
            when (v) {
                is Node -> if (f.type == "v" || f.type == "l") v.toString() else v.tree(max - 1)
                is Ref,
                is DartName -> v.toString()
                else -> v
            }
        out[f.name] = if (entry is List<*>) entry.map { show(requireNotNull(it)) } else show(entry)
    }
    return out
}

private fun describe(
    file: File,
    filter: String?,
    className: String?,
    member: String?,
    body: Boolean
): List<Map<String, Any?>> {
    val result = mutableListOf<Map<String, Any?>>()
    for (r in KernelReader.components(file)) {
        r.validate()
        val libs = r.libraries.keys
        val details =
            if (filter != null && Ref(filter) in libs) {
                val lib = r.load(filter)
                val owner =
                    if (className != null)
                        lib.nodes("classes").singleOrNull { it.name == className }
                            ?: error("No class $className in $filter")
                    else lib
                val fields =
                    if (member != null)
                        owner
                            .members()
                            .filter { it.name == member }
                            .also { require(it.isNotEmpty()) { "No member $member" } }
                    else owner.members()
                mapOf(
                    "uri" to filter,
                    "class" to className,
                    "classes" to lib.nodes("classes").map { it.name },
                    "supertype" to owner.opt("supertype")?.toString(),
                    "members" to fields.map { it.tree(if (body) 256 else 2) })
            } else null
        result.add(
            mapOf(
                "format" to Kind.VERSION,
                "sdk" to r.sdk,
                "libraries" to libs.size,
                "entry" to r.main?.toString(),
                "sources" to r.sources.size,
                "constants" to r.constantOffsets.size,
                "metadata" to r.metadata.map { it.tag },
                "kotlin" to libs.filter { kotlinSource(r.fileUri(it)) }.map { it.name },
                "selection" to details))
    }
    require(filter == null || result.any { it["selection"] != null }) { "Unknown Kernel library $filter" }
    return result
}

internal fun inspectCommand(args: Array<String>) {
    val file = File(args[1])
    val json =
        when (args[0]) {
            "--dill-test" -> testBodies(file, args[2], args.getOrNull(3))
            "--dill-aot" -> aotBodies(file, args[2], args.getOrNull(3))
            "--dill-read" -> inspectApplication(file.parentFile, file, args[2])
            "--dill-describe" ->
                describe(
                    file,
                    args[2].ifEmpty { null },
                    args[3].ifEmpty { null },
                    args[4].takeUnless { it == "*" },
                    args[5] == "true")
            else -> error("Unknown Kernel inspection command")
        }
    println(GsonBuilder().disableHtmlEscaping().serializeSpecialFloatingPointValues().create().toJson(json))
}
