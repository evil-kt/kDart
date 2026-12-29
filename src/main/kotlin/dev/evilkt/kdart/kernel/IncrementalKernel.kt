package dev.evilkt.kdart.kernel

import com.google.gson.Gson
import dev.evilkt.kmr.compiler.*
import dev.evilkt.kmr.type.SymbolId
import dev.evilkt.kdart.kernel.Kind.*
import java.io.File
import java.security.MessageDigest

private fun Json.identifier() = SymbolId(text("module"), text("key"))

/** The serialized IR contains all lowered effects, including DSL transformations that depend on other files. */
internal class IrFragment(private val json: Json) {
    // Gson tree equality conflates some large integer values and signed zero.
    // In-memory body shares are exact. Otherwise compare the original spelling.
    override fun equals(other: Any?) =
        other is IrFragment && (json === other.json || json.toString() == other.json.toString())

    override fun hashCode() = json.toString().hashCode()
}

private fun snapshot(ir: Json, sources: Map<String, String>): ModuleState<IrFragment> {
    val module = ir.name
    val states = linkedMapOf<SymbolId, SymbolState<IrFragment>>()
    val dependencies =
        ir.list("dependencies").mapTo(linkedSetOf()) {
            SymbolDependency(
                it.child("from").identifier(), it.child("to").identifier(), DependencySite.valueOf(it.text("site")))
        }
    val bodies = ir.child("bodies")
    val locations = ir.child("locations")
    fun collect(source: String, declaration: Json, owner: SymbolId?) {
        val key = declaration.text("key")
        val id = SymbolId(module, key)
        // A class's layout includes its member signatures. Initializers of
        // instance properties execute in the constructor, not in the getter.
        val item =
            SymbolState(
                source, IrFragment(declaration), bodies.opt(key)?.let(::IrFragment), IrFragment(locations.child(key)), owner)
        require(states.put(id, item) == null)
        if (owner != null && declaration.op == "property" && !declaration.flag("static")) {
            dependencies += SymbolDependency(owner, id, DependencySite.INLINE)
        }
        for (member in declaration.list("members")) collect(source, member, id)
    }
    for (file in ir.list("files")) {
        for (decl in file.list("declarations")) collect(file.text("path"), decl, null)
    }
    return ModuleState(module, ir.child("types").toString().ifEmpty { "{}" }, sources, states, dependencies)
}

private fun File.rootUri() = absoluteFile.toPath().normalize().toUri().toASCIIString().trimEnd('/') + "/"

internal class IncrementalKernel(private val program: Program, session: KernelSession?) {
    private val dir = program.dir
    private val previous = dir.resolve("previous")
    private val state = previous.resolve("lowering.json").takeIf { it.isFile }?.let(::readJson)
    private val current = dir.resolve("next").also { it.mkdirs() }
    private val calls = linkedMapOf<String, List<Map<String, Any>>>()
    private var reused = 0
    private var shifted = 0
    private val oldIr = state?.let { session?.previousIr ?: readJson(previous.resolve("kernel.json")) }
    private val reusedByFile = linkedMapOf<String, Int>()
    private val hashes =
        program.files.associate {
            it.name to
                java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(it.text.toByteArray()))
        }
    val snapshot = snapshot(program.data, hashes)
    private val plan =
        IncrementalPlanner.plan(
            state?.let { info ->
                session?.previousState ?: snapshot(
                    requireNotNull(oldIr), info.child("sources").entrySet().associate { it.key to it.value.asString })
            },
            snapshot)
    fun changedUnits(): Set<String> {
        require(state != null) { "Delta requires a validated previous module" }
        val dirty = plan.sources.changed + plan.recompile
        return program.files.filter { it.name in dirty }.mapTo(linkedSetOf()) { it.unit }
    }

    private val reader = state?.let { KernelReader(previous.resolve("module.dill"), program.sdk) }
    private val scope = reader?.let { KernelScope(it) }

    /** CFE records staging paths. Re-root the source table before sending cached libraries back to the SDK. */
    private var retainedRoot: String? = null
    private var reusedHost = false

    fun originalRoot() = File(java.net.URI(requireNotNull(retainedRoot)))

    fun host(rebase: Boolean): KernelReader {
        val host = KernelReader(previous.resolve("base.dill"), program.sdk)
        if (!rebase) return host
        val from = requireNotNull(state).text("root")
        require(from.isNotEmpty())
        val to = dir.rootUri()
        val paths = host.sources.filter { it.startsWith(from) }.associateWith { to + it.removePrefix(from) }
        return if (paths.isEmpty()) host else KernelReader(KernelWriter(program.sdk, host).relocate(paths), program.sdk)
    }

    fun prepare(world: World, cacheBase: Boolean, keepBase: Boolean, inMemory: Boolean) {
        reusedHost = inMemory
        if (keepBase) retainedRoot = requireNotNull(state).text("root")
        if (cacheBase) {
            val output = current.resolve("base.dill")
            if (keepBase) java.nio.file.Files.move(previous.resolve("base.dill").toPath(), output.toPath())
            else output.writeBytes(world.host.bytes)
        }
        val prior = reader ?: return
        // A cached expression can share a constant with the platform. Restore
        // this identity before resolving a single old body to avoid emitting copies.
        for ((index, hostIndex) in requireNotNull(state).child("constants").entrySet()) {
            prior.constants[index.toInt()] = world.host.constant(hostIndex.asInt)
        }
    }

    private fun constants(world: World): Sequence<Node> =
        world.libraries.values
            .asSequence()
            .flatMap { sequenceOf(it) + it.nodes("classes").asSequence() }
            .flatMap { it.nodes("fields").asSequence() }
            .filter { it.flag(Storage.CONST) && it.opt("initializer")?.kind == ConstantExpression }

    /** Enum entries and const fields are shared by the fresh layout and old methods. */
    fun bindConstants(world: World) {
        val prior = reader ?: return
        val pool = requireNotNull(state).child("fields")
        for (field in constants(world)) {
            val index = pool[field.ref().toString()]?.asInt ?: continue
            prior.constants[index] = field.child("initializer").child("constant")
        }
    }

    fun implement(world: World, declaration: Declaration, build: () -> Unit) {
        val key = declaration.key
        val members = world.applicationMembers[key].orEmpty()
        val start = world.calls.size
        val id = SymbolId(program.name, key)
        val reasons = plan.invalidated[id].orEmpty()
        val move =
            if (oldIr != null &&
                ChangeReason.LOCATION in reasons &&
                reasons.all { it == ChangeReason.LOCATION || it == ChangeReason.IMPLEMENTATION })
                SourceShift.between(oldIr, declaration)
            else null
        val saved =
            if (scope != null && (id in plan.reusable || move != null) && members.isNotEmpty())
                members.map { scope.lookup(it.ref()) }
            else emptyList()
        val priorCalls = state?.child("calls")?.list(key).orEmpty()
        if (saved.isNotEmpty() &&
            saved.indices.all { i ->
                val old = saved[i]
                old != null &&
                    old.kind == members[i].kind &&
                    old["uri"] == members[i]["uri"] &&
                    (move == null || move.canMove(old))
            }) {
            for ((i, target) in members.withIndex()) {
                val old = requireNotNull(saved[i])
                // Replace the entire member payload. A variable use must still
                // refer to the formal parameter of its own decoded function.
                move?.move(old)
                old.data.copyInto(target.data)
                if (target.isImplementation()) {
                    world.mark(target, declaration)
                    reused++
                    if (move != null) shifted++
                    val name = declaration.file.name
                    reusedByFile[name] = 1 + (reusedByFile[name] ?: 0)
                }
            }
            for (call in priorCalls) {
                world.calls +=
                    mapOf(
                        "from" to call.text("from"),
                        "to" to call.text("to"),
                        "name" to call.name,
                        "offset" to call.number("offset") + (move?.delta ?: 0))
            }
        } else build()
        if (world.calls.size > start) calls[key] = world.calls.subList(start, world.calls.size).toList()
    }

    fun finish(world: World, modulePool: Map<Node, Int>) {
        val fields =
            constants(world).associate {
                it.ref().toString() to modulePool.getValue(it.child("initializer").child("constant"))
            }
        val constants = sortedMapOf<Int, Int>()
        world.host.constants.forEachIndexed { i, v -> if (v != null) modulePool[v]?.let { constants[it] = i } }
        val stats =
            mapOf(
                "reusedHost" to reusedHost,
                "changed" to plan.sources.changed.sorted(),
                "invalidatedFiles" to plan.recompile.sorted(),
                "changedSignatures" to plan.changedSignatures.map { it.key }.sorted(),
                "invalidated" to plan.invalidated.mapKeys { it.key.key },
                "removed" to plan.removed.map { it.key },
                "reusedBodies" to reused,
                "relocatedBodies" to shifted,
                "emittedBodies" to world.implemented.size - reused,
                "reusedByFile" to reusedByFile)
        current
            .resolve("lowering.json")
            .writeText(
                Gson()
                    .toJson(
                        mapOf(
                            "sources" to hashes,
                            "calls" to calls,
                            "constants" to constants,
                            "fields" to fields,
                            "root" to (retainedRoot ?: dir.rootUri()))))
        dir.resolve("kernel-stats.json").writeText(Gson().toJson(stats))
    }
}
