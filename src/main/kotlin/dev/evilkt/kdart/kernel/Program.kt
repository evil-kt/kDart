package dev.evilkt.kdart.kernel

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File

internal typealias Json = JsonObject

internal fun Json.text(key: String, fallback: String = ""): String = get(key)?.asString ?: fallback

internal fun Json.number(key: String, fallback: Int = 0): Int = get(key)?.asInt ?: fallback

internal fun Json.flag(key: String): Boolean = get(key)?.asBoolean ?: false

internal fun Json.child(key: String): Json = opt(key) ?: error("Missing $key in ${text("op")} at $at")

internal fun Json.opt(key: String): Json? = get(key)?.asJsonObject

internal fun Json.list(key: String): List<Json> = getAsJsonArray(key)?.map { it.asJsonObject }.orEmpty()

internal fun Json.strings(key: String): List<String> = getAsJsonArray(key)?.map { it.asString }.orEmpty()

internal val Json.op
    get() = text("op")
internal val Json.name
    get() = text("name")
internal val Json.at
    get() = number("at", -1)
internal val Json.type
    get() = child("type")

internal fun readJson(file: File): Json = file.bufferedReader().use { JsonParser.parseReader(it).asJsonObject }

internal fun unitName(name: String) = if (name == "main") "main.dart" else "$name.g.dart"

internal class Declaration(val file: SourceFile, val header: Json, val owner: Declaration? = null) {
    val key = header.text("key")
    val location = file.program.locations.child(key)
    val implementation = file.program.bodies.opt(key)
    val name = header.name
    val op = header.op
    val members: List<Declaration> = header.list("members").map { Declaration(file, it, this) }
    val params = header.list("params")
    val offset = location.number("offset")
    val start = location.at
    val end = location.number("end") - 1

    fun code(key: String) = implementation?.opt(key)

    fun sequence(key: String) = implementation?.list(key).orEmpty()

    fun parameterOffset(i: Int) = location.getAsJsonArray("parameters")[i].asInt

    val storage: String
        get() =
            when {
                code("lazy") != null -> "_lazy_$name"
                header.flag("readonly") && code("getter") == null -> "_slot_$name"
                else -> name
            }

    inline fun <T> located(block: () -> T): T =
        try {
            block()
        } catch (e: Exception) {
            throw IllegalStateException("${file.position(start)}: $name: ${e.message}", e)
        }
}

internal class SourceFile(val program: Program, info: Json) {
    val name: String = info.text("path")
    val unit = info.text("unit")
    val uri = "org-dartlang-kdart:/${program.name}/$name"

    init {
        require(name.matches(Regex("[a-zA-Z][a-zA-Z0-9_]*\\.kt")) && unit.matches(Regex("[a-z][a-z0-9_]*")))
    }

    val text: String = program.dir.resolve(name).readText().replace("\r\n", "\n")
    val declarations = info.list("declarations").map { Declaration(this, it) }

    fun position(at: Int): String {
        val prefix = text.take(at.coerceIn(0, text.length))
        return "$name:${prefix.count{it=='\n'}+1}:${prefix.length-prefix.lastIndexOf('\n')}"
    }
}

/** Per-declaration imports. Share only when the exact signature and body trees survived lowering. */
internal class Imports(val unit: String, val header: Json, val body: Json?) {
    val libraries = linkedSetOf<String>()
    val conditional = linkedSetOf<String>()
    var properties = false
}

internal class Program(
    val dir: File,
    val data: Json = readJson(dir.resolve("kernel.json")),
    session: KernelSession? = null
) {
    val name = data.name
    val types = data.child("types")
    val bodies = data.child("bodies")
    val locations = data.child("locations")
    val files = data.list("files").map { SourceFile(this, it) }
    val units = files.filter { it.declarations.isNotEmpty() }.groupBy { it.unit }
    val declarations = files.flatMap { it.declarations }
    val bindings =
        readJson(dir.resolve("analyzer.json")).list("libraries").associate { lib ->
            lib.text("library") to
                (lib.list("functions") + lib.list("classes").mapNotNull { it.opt("constructor") }).associateBy { it.name }
        }
    private val unitOps = setOf("read", "new", "static", "reference", "tearOff")
    val conditional = mutableSetOf<String>()
    val imports = linkedMapOf<String, MutableSet<String>>()
    val usesProperties = mutableSetOf<String>()
    val target = readJson(dir.resolve("target.json"))
    val binary = BinaryLibraries(dir, target)
    val web = target.flag("web")
    private val pkg = target.text("package")
    val sdk = target.text("sdk")
    val prefix = if (pkg.isNotEmpty()) "package:$pkg/" else target.text("prefix", "package:$name/")

    fun uri(unit: String) = prefix + unitName(unit)

    fun bindingUri(alias: String) = binary.uris[alias] ?: (prefix + alias + ".dart")

    fun selected(symbol: Json) = if (web && symbol.has("web")) symbol.text("web") else symbol.text("library")

    fun symbolUri(symbol: Json): String {
        if (symbol.has("unit")) return uri(symbol.text("unit"))
        val id = selected(symbol)
        return if (id.contains(':')) id else prefix + id
    }

    private fun Imports.dependency(symbol: Json) {
        if (symbol.has("web")) {
            conditional.add(symbol.text("web"))
            conditional.add(symbol.text("library"))
        }
        val uri = symbolUri(symbol)
        if (uri != uri(unit)) libraries.add(uri)
    }

    private fun Imports.scan(x: com.google.gson.JsonElement) {
        if (x.isJsonArray) x.asJsonArray.forEach { scan(it) }
        if (!x.isJsonObject) return
        val j = x.asJsonObject
        val list = libraries
        if (j.op == "native") dependency(j.child("target"))
        if (j.op == "reference" ||
            j.has("lazy") && j.opt("lazy") != null ||
            j.name == "KMutableProperty0" || j.name == "KProperty0") {
            properties = true
            list.add(prefix + "kdart_properties.dart")
        }
        if (j.has("nullable")) {
            if (j.name == "kdart.Future") list.add("dart:async") else types.opt(j.name)?.let { dependency(it) }
            if (j.name.startsWith("dart.") && !types.has(j.name)) list.add(bindingUri(j.name.split('.')[1]))
            if (j.name.startsWith("kflutter.") && !types.has(j.name)) list.add(prefix + "kflutter.dart")
        }
        if (j.has("unit") && !j.has("receiver") && j.op in unitOps && j.text("unit") != unit && j.text("unit") in units)
            list.add(uri(j.text("unit")))
        if (j.op == "import") list.add(bindingUri(j.text("library")))
        if (j.text("symbol").startsWith("kdart.")) list.add("dart:async")
        for (v in j.entrySet()) scan(v.value)
    }

    val activeUnits: Set<String>

    init {
        require(data.number("schema") == 2 && name.matches(Regex("[a-zA-Z][a-zA-Z0-9_-]*"))) { "Invalid kDart IR" }
        val keys = mutableSetOf<String>()
        val previous = session?.imports?.takeIf { session.previousIr?.opt("types") === types }.orEmpty()
        val index = mutableMapOf<String, Imports>()
        fun collect(d: Declaration) {
            require(keys.add(d.key) && d.key.isNotEmpty()) { "Duplicate definition ${d.key}" }
            require(d.header.strings("slots").toSet() == d.implementation?.keySet().orEmpty()) {
                "Invalid body binding for ${d.key}"
            }
            val unit = d.file.unit
            val cached = previous[d.key]
            val usage = if (cached != null && cached.unit == unit &&
                cached.header === d.header && cached.body === d.implementation) cached
            else Imports(unit, d.header, d.implementation).apply {
                scan(d.header)
                d.implementation?.let { scan(it) }
            }
            if (session != null) index[d.key] = usage
            imports.getOrPut(unit) { linkedSetOf() }.addAll(usage.libraries)
            conditional.addAll(usage.conditional)
            if (usage.properties) usesProperties.add(unit)
            d.members.forEach(::collect)
        }
        declarations.forEach(::collect)
        require(keys == locations.keySet() && keys.containsAll(bodies.keySet())) {
            "Orphaned declaration or implementation"
        }
        val selected = imports.values.flatten().toSet()
        val roots = target.strings("roots")
        val active = linkedSetOf<String>()
        fun include(key: String) {
            if (key !in units || !active.add(key)) return
            for (other in units.keys) if (uri(other) in imports[key].orEmpty()) include(other)
        }
        if (roots.isNotEmpty()) roots.forEach(::include)
        else for (unit in units.keys) if (unitName(unit) !in conditional || uri(unit) in selected) include(unit)
        activeUnits = active
        session?.imports = index
    }

    val activeFiles
        get() = files.filter { it.unit in activeUnits && it.declarations.isNotEmpty() }

    fun targets(): Map<String, Any> {
        val owned = units.keys.map(::uri)
        val deps =
            activeUnits
                .flatMap { imports[it].orEmpty() }
                .filterNot { it in owned || it in binary.uris.values }
                .toSortedSet()
        return mapOf(
            "units" to activeUnits,
            "imports" to deps,
            "properties" to activeUnits.any { it in usesProperties },
            "prefix" to prefix)
    }
}
