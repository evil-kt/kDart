package dev.evilkt.kdart

import com.google.gson.JsonObject
import dev.evilkt.kmr.compiler.*
import dev.evilkt.kmr.type.SymbolId

internal data class IrLocation(val at: Int, val end: Int, val offset: Int, val parameters: List<Int>)

internal data class IrProgram(
    val schema: Int,
    val name: String,
    val files: List<IrFile>,
    val types: Map<String, IrSymbol>,
    val bodies: Map<String, IrNode>,
    val locations: Map<String, IrLocation>,
    val dependencies: Set<SymbolDependency>
)

/**
 * Separate declaration identity from body content and source positions. Default values and constants are visible to
 * consumers, so they belong to signatures. Lambda and local function definitions stay inside their enclosing body.
 */
internal class KernelPlan(private val analysis: ModuleAnalysis, private val types: Map<String, IrSymbol>) {
    private val module = analysis.input.name
    private val builder = ModuleIrBuilder<IrNode, IrNode>(module)
    private val locations = linkedMapOf<String, IrLocation>()
    private val origins = mutableMapOf<Span, SymbolId>()
    private val roots = mutableMapOf<Pair<String, String>, SymbolId>()
    private val owners = mutableMapOf<SymbolId, MutableList<SymbolId>>()
    private val definitions = mutableMapOf<SymbolId, IrNode>()
    private val implementations = mutableMapOf<SymbolId, IrNode>()
    private val dartModule = if (module == "dart") "dart:source" else "dart"
    private val binaryTypes = mutableMapOf<String, SymbolId>()
    private val binaryMembers = mutableMapOf<String, SymbolId>()

    init {
        // Import aliases are local to the consumer. Dependencies on the same
        // defining declaration must agree even through two different facades.
        fun id(entry: JsonObject) = SymbolId("dart:kernel", entry["canonical"].asString)
        fun members(prefix: String, owner: JsonObject, group: String) {
            for (element in owner.getAsJsonArray(group)) {
                val item = element.asJsonObject
                binaryMembers["$prefix.${item["name"].asString}"] = id(item)
            }
        }
        for (library in dartLibraries(analysis.input).filter { it.has("kernelUri") }) {
            val prefix = "dart.${library["library"].asString}"
            members(prefix, library, "functions")
            members(prefix, library, "properties")
            for (element in library.getAsJsonArray("classes")) {
                val cls = element.asJsonObject
                val name = "$prefix.${cls["name"].asString}"
                binaryTypes[name] = id(cls)
                cls.getAsJsonObject("constructor")?.let { binaryMembers[name] = id(it) }
                members(name, cls, "fields")
                members(name, cls, "methods")
            }
        }
    }

    private fun stripPositions(value: Any?): Any? =
        when (value) {
            is List<*> -> value.map { stripPositions(it) }
            is Map<*, *> ->
                value.entries
                    .filterNot { it.key in listOf("at", "end", "offset") }
                    .associate { it.key to stripPositions(it.value) }
            else -> value
        }

    @Suppress("UNCHECKED_CAST")
    private fun declare(file: IrFile, item: IrNode, owner: SymbolId? = null): SymbolId {
        val kind = item.getValue("op") as String
        val name = item.getValue("name") as String
        val parents = if (owner == null) emptyList() else listOf(definitions.getValue(owner).getValue("name") as String)
        val id = LinkName(module, file.unit, parents, kind, name).symbol()
        val start = item.getValue("at") as Int
        val end = item.getValue("end") as Int
        val params = item["params"] as? List<IrNode> ?: emptyList()
        locations[id.key] = IrLocation(start, end, item["offset"] as? Int ?: start, params.map { it["at"] as Int })
        val origin = Span(file.path, start, end)
        if (owner == null) roots[file.unit to name] = id else owners.getOrPut(owner) { mutableListOf() } += id
        origins.putIfAbsent(origin, id)
        val split =
            when (kind) {
                "class" -> setOf("init", "superArgs")
                "function" -> setOf("body")
                "property" -> if (item["const"] == true) emptySet() else setOf("value", "getter", "setter", "lazy")
                else -> emptySet()
            }
        val body = item.filter { (k, v) -> k in split && v != null && (v !is List<*> || v.isNotEmpty()) }
        val signature =
            (stripPositions(item - split - "members") as IrNode) + mapOf("key" to id.key, "slots" to body.keys.sorted())
        builder.declare(id, signature, owner, origin)
        definitions[id] = signature
        if (body.isNotEmpty()) {
            builder.implement(id, body)
            implementations[id] = body
        }
        for (member in item["members"] as? List<IrNode> ?: emptyList()) declare(file, member, id)
        return id
    }

    private fun dependencies(from: SymbolId, value: Any?, site: DependencySite) {
        fun edge(to: SymbolId?) {
            if (to != null && to != from) builder.reference(from, to, site)
        }
        when (value) {
            is IrType -> {
                if (value.parameter != null) return
                dependencies(from, types[value.name], site)
                value.args.forEach { dependencies(from, it, site) }
                if (value.name.startsWith("dart.")) edge(binaryTypes[value.name] ?: SymbolId(dartModule, value.name))
            }
            is IrSymbol -> {
                value.unit?.let { edge(roots[it to value.name]) }
                listOfNotNull(value.library, value.web).forEach { edge(SymbolId(dartModule, "$it#${value.name}")) }
            }
            is Map<*, *> -> {
                val unit = value["unit"] as? String
                val name = value["name"] as? String
                if (unit != null && name != null) edge(roots[unit to name] ?: binaryMembers["dart.$unit.$name"])
                if (value["op"] == "import") {
                    val alias = value["library"]
                    edge(binaryMembers["dart.$alias.$name"] ?: SymbolId(dartModule, "$alias.dart#$name"))
                } else if (value["symbol"] is String) {
                    edge(binaryMembers[value["symbol"] as String])
                }
                value.values.forEach { dependencies(from, it, site) }
            }
            is List<*> -> value.forEach { dependencies(from, it, site) }
        }
    }

    fun build(files: List<IrFile>): IrProgram {
        val groups = files.map { file -> file.declarations.map { declare(file, it) } }
        for ((id, sig) in definitions) dependencies(id, sig, DependencySite.SIGNATURE)
        for ((id, body) in implementations) dependencies(id, body, DependencySite.IMPLEMENTATION)
        val byFile =
            origins.entries
                .groupBy { it.key.path }
                .mapValues { it.value.sortedBy { entry -> entry.key.end - entry.key.start } }
        for (ref in analysis.result.references) {
            val target = origins[ref.target] ?: continue
            val caller =
                byFile[ref.use.path]
                    ?.firstOrNull { (span, _) -> ref.use.start >= span.start && ref.use.end <= span.end }
                    ?.value ?: continue
            if (caller != target)
                builder.reference(
                    caller,
                    target,
                    if (caller in implementations) DependencySite.IMPLEMENTATION else DependencySite.SIGNATURE)
        }
        val graph = builder.build()
        fun signature(id: SymbolId): IrNode {
            val sig = graph.declarations.getValue(id).signature
            return if (sig["op"] == "class") sig + ("members" to owners[id].orEmpty().map(::signature)) else sig
        }
        return IrProgram(
            2,
            module,
            files.mapIndexed { i, file -> file.copy(declarations = groups[i].map(::signature)) },
            types,
            graph.bodies.mapKeys { it.key.key },
            locations,
            graph.dependencies)
    }
}
