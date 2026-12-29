package dev.evilkt.kdart.kernel

import com.google.gson.Gson
import dev.evilkt.kdart.kernel.Kind.*
import java.io.File

/**
 * Projection for the existing KMR Dart platform. A dependency may be a complete CFE component or a Kotlin module with
 * unresolved SDK references. Only explicit library URIs are made visible to K2.
 */
internal class BinaryLibraries(private val dir: File, target: Json) {
    private val sdk = target.text("sdk")
    private val imports = target.list("kernelLibraries")
    val uris = imports.associate { it.name to it.text("uri") }
    private val aliases = uris.entries.associate { Ref(it.value) to it.key }
    private val readers = mutableMapOf<String, KernelReader>()
    private val publicTypes = mutableMapOf<Ref, String>()
    private val publicClasses = mutableMapOf<Ref, Node>()

    private fun reader(spec: Json): KernelReader {
        val path = spec.text("file")
        require(path.matches(Regex("dependency-[0-9]+\\.dill"))) { "Invalid binary dependency file" }
        val reader = readers.getOrPut(path) { KernelReader(dir.resolve(path)) }
        require(reader.sdk == sdk.take(10) || spec.flag("platform") && reader.sdk == "0000000000") {
            "Kernel SDK ${reader.sdk} does not match $sdk"
        }
        require(reader.problems.isEmpty()) { "Errors in $path" }
        require(Ref(spec.text("uri")) in reader.libraries) { "Missing Kernel library ${spec.text("uri")} in $path" }
        val js = Ref("dart:_js_helper") in reader.libraries
        if (core in reader.libraries) require(js == targetWeb) { "Kernel target mismatch for ${spec.text("uri")}" }
        return reader
    }

    private val targetWeb = target.flag("web")

    private fun project(t: Node, binders: List<String>): Map<String, Any> {
        val nullable = t.nullability == NULLABLE
        fun scalar(library: String, name: String) = mapOf("name" to name, "library" to library, "nullable" to nullable)
        if (t.kind == VoidType) return scalar("dart_core", "void") + ("nullable" to false)
        if (t.kind == DynamicType) return scalar("dart_core", "Object")
        if (t.kind == NullType || t.kind == NeverType) return scalar("dart_core", "Never")
        if (t.kind == TypeParameterType) {
            val parameter = binders.getOrNull(t.int("index")) ?: error("Unbound type parameter $t")
            return mapOf("parameter" to parameter, "nullable" to nullable)
        }
        if (t.isFunction) {
            require(
                t.parameters.isEmpty() && t.named.isEmpty() && t.int("required", t.positional.size) == t.positional.size) {
                    "Expected positional callback, got $t"
                }
            return mapOf(
                "returns" to project(t.result, binders),
                "parameters" to t.positional.map { project(it, binders) },
                "nullable" to nullable)
        }
        require(t.isInterface) { "Unsupported public Kernel type $t" }
        val id = t.ref()
        if (id == core.child("List")) return mapOf("list" to project(t.arguments.single(), binders), "nullable" to nullable)
        if (id == core.child("Map") ||
            id == core.child("Set") ||
            id == core.child("Iterable") ||
            id == async.child("Future")) {
            return scalar(if (id.library == core) "dart_core" else "dart_async", id.name) +
                ("arguments" to t.arguments.map { project(it, binders) })
        }
        val lib =
            if (id.library == core) "dart_core"
            else publicTypes[id] ?: aliases[id.library] ?: error("Declare the Kernel library ${id.library} to use $id")
        val result = scalar(lib, id.name)
        if (t.arguments.isEmpty()) return result
        return result + ("arguments" to t.arguments.map { project(it, binders) })
    }

    private fun symbol(n: Node) =
        mapOf("name" to n.name, "source" to n.string("uri"), "offset" to n.int("at", -1), "canonical" to n.ref().toString())

    // Kernel indices include enclosing class parameters in an instance method.
    // Fresh names prevent a shadowing parameter from capturing its outer binder.
    private class Binders(outer: List<String>, val parameters: List<Node>) {
        val names = outer + parameters.indices.map { "T" + (outer.size + it) }
    }

    private fun variables(scope: Binders): List<Map<String, Any>> {
        val names = scope.names.takeLast(scope.parameters.size)
        return scope.parameters.mapIndexed { index, v ->
            mapOf("name" to names[index], "bound" to project(v.child("bound"), scope.names))
        }
    }

    private fun callable(n: Node, outer: List<String> = emptyList()): Map<String, Any> {
        val fn = n.function
        val scope = Binders(outer, fn.parameters)
        val params =
            fn.vars.mapIndexed { i, p ->
                val named = p.kind == NamedParameter
                val optional = if (named) !p.flag(Param.REQUIRED) else i >= fn.int("required")
                mapOf("name" to p.name, "type" to project(p.type, scope.names), "named" to named, "optional" to optional)
            }
        return symbol(n) +
            mapOf("type" to project(fn.result, scope.names), "parameters" to params, "typeParameters" to variables(scope))
    }

    private fun fields(c: Node, static: Boolean, binders: List<String> = emptyList()): List<Map<String, Any>> {
        val members = c.members().filter { it.isStatic == static && visible(it.name) }
        return members
            .filter { it.kind == Field || it.isGetter }
            .map { f ->
                val writable =
                    if (f.kind == Field) f["setter"] != null else members.any { it.isSetter && it.name == f.name }
                symbol(f) + mapOf("type" to project(f.getterType, binders), "writable" to writable)
            }
    }

    private fun visible(name: String) = name.matches(Regex("[A-Za-z][A-Za-z0-9_]*"))

    private fun parents(c: Node) =
        (listOfNotNull(c.opt("supertype")) + c.nodes("interfaces")).filter { it.isInterface && it.ref() in publicClasses }

    private fun klass(c: Node): Map<String, Any> {
        val scope = Binders(emptyList(), c.parameters)
        val inherited = mutableSetOf<String>()
        val seen = mutableSetOf<Ref>()
        fun inherit(klass: Node) {
            for (p in parents(klass)) if (seen.add(p.ref())) {
                val base = publicClasses.getValue(p.ref())
                for (member in base.members()) if (member.kind != Constructor && !member.isStatic) inherited += member.name
                inherit(base)
            }
        }
        inherit(c)
        val methods = c.nodes("procedures").filter { !it.isStatic && it.int("kind") == Method.NORMAL && visible(it.name) }
        val shape =
            symbol(c) +
                mapOf(
                    "protocols" to parents(c).map { project(it, scope.names) },
                    "fields" to fields(c, false, scope.names).map { it + ("override" to (it["name"] in inherited)) },
                    "methods" to
                        methods.map {
                            val override = it.name in inherited || it.name == "toString" && it.function.vars.isEmpty()
                            callable(it, scope.names) + ("override" to override)
                        },
                    "typeParameters" to variables(scope))
        val ctor = if (c.flag(1)) null else c.nodes("constructors").singleOrNull { it.name.isEmpty() }
        return if (ctor == null) shape
        else
            shape +
                ("constructor" to
                    (callable(ctor, scope.names) + mapOf("kind" to "constructor", "name" to c.name, "target" to c.name)))
    }

    /**
     * Use the actual export table. A facade can expose a type from a private implementation file without exposing every
     * other name in that file. Keep the defining canonical ref.
     */
    private fun view(spec: Json): Node {
        val source = reader(spec)
        val lib = source.load(spec.text("uri"))
        val selection = spec.strings("show").toSet()
        fun selected(name: String) = visible(name) && (name in selection || selection.isEmpty() && name != "main")
        val scopes = mutableMapOf<KernelReader, KernelScope>()
        val exports =
            lib.refs("exports")
                .filter { selected(it.name) }
                .map { ref ->
                    val owner =
                        if (ref.library in source.libraries) source
                        else readers.values.singleOrNull { ref.library in it.libraries }
                    require(owner != null) { "Missing defining library for export $ref" }
                    scopes.getOrPut(owner) { KernelScope(owner) }.resolve(ref)
                }
        val declarations =
            (lib.nodes("classes") + lib.members() + exports).filter { selected(it.name) }.distinctBy { it.ref() }
        val classes = declarations.filter { it.kind == Class }
        for (klass in classes) {
            publicTypes.putIfAbsent(klass.ref(), spec.name)
            publicClasses.putIfAbsent(klass.ref(), klass)
        }
        return lib.copy(
            "classes" to classes,
            "procedures" to declarations.filter { it.kind == Procedure },
            "fields" to declarations.filter { it.kind == Field })
    }

    fun projectAll(): List<Map<String, Any>> {
        imports.forEach(::reader)
        val views = imports.map { it to view(it) }
        return views.map { (spec, lib) ->
            val selection = spec.strings("show").toSet()
            val functions =
                lib.nodes("procedures").filter { it.int("kind") == Method.NORMAL && !it.flag(16) && !it.flag(128) }
            val classes = lib.nodes("classes")
            val properties = fields(lib, true)
            val available = (functions + classes).map { it.name }.toSet() + properties.map { it["name"] }
            require(available.containsAll(selection)) {
                "Missing public Kernel names in ${lib.ref()}: ${selection-available}"
            }
            mapOf(
                "schema" to 1,
                "library" to spec.name,
                "kernelUri" to spec.text("uri"),
                "functions" to functions.map { callable(it) },
                "classes" to classes.map(::klass),
                "properties" to properties)
        }
    }

    /**
     * Retain the exact defining library. Copy transitive non-platform dependencies only once, regardless of how many
     * aliases import them.
     */
    fun link(platform: KernelReader): KernelReader {
        if (imports.isEmpty()) return platform
        val required = linkedMapOf<Ref, Node>()
        val owners = mutableMapOf<Ref, KernelReader>()
        val sources = linkedMapOf<String, KernelSource>()
        // When K2 projects an SDK library, resolve its symbols in the already
        // linked platform. Re-serializing it would duplicate dart:core identities.
        val entries = imports.filterNot { it.flag("platform") }.map { Ref(it.text("uri")) to reader(it) }
        for (spec in imports.filter { it.flag("platform") }) {
            val id = Ref(spec.text("uri"))
            require(id in platform.libraries) { "Missing target platform library $id" }
        }
        if (entries.isEmpty()) return platform
        fun include(id: Ref, r: KernelReader) {
            if (id in platform.libraries) return
            val owner =
                if (id in r.libraries) r
                else readers.values.singleOrNull { id in it.libraries } ?: error("Missing transitive Kernel dependency $id")
            val previous = owners.putIfAbsent(id, owner)
            if (previous != null) {
                require(previous === owner) { "Conflicting definitions of $id" }
                return
            }
            val lib = owner.load(id)
            required[id] = lib
            for (dep in lib.nodes("dependencies")) include(dep.ref("target"), owner)
            // A partial component can use a canonical name through a re-export
            // even if there is no direct import edge to its defining library.
            lib.visit { n ->
                for (field in n.kind.fields) {
                    val v = n.data[field.index]
                    if (v is Ref && v.library != id) include(v.library, owner)
                    if (v is List<*> && field.type == "r") v.filterIsInstance<Ref>().forEach { include(it.library, owner) }
                }
            }
        }
        for ((id, r) in entries) {
            require(id !in platform.libraries) { "Kernel dependency $id shadows a host library" }
            include(id, r)
        }
        for (reader in owners.values.toSet()) for (i in reader.sources.indices) {
            val uri = reader.sources[i]
            if (uri !in platform.sources) sources[uri] = reader.source(i)
        }
        return KernelReader(
            KernelWriter(sdk, platform).encode(required.values.toList(), sources.values.toList(), null), sdk)
    }
}

internal fun projectDependencies(dir: File) {
    val model = BinaryLibraries(dir, readJson(dir.resolve("target.json")))
    dir.resolve("kernel-bindings.json").writeText(Gson().toJson(model.projectAll()) + "\n")
}
