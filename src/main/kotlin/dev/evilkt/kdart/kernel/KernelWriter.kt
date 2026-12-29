package dev.evilkt.kdart.kernel

import dev.evilkt.kdart.kernel.Kind.*
import java.io.File

/** A self-contained payload for an SDK or plugin metadata repository. */
data class KernelMetadata(val repository: String, val target: Node, val payload: ByteArray)

/**
 * Writes an independent module or adds libraries to an immutable host. Existing library bytes and SDK metadata keep
 * their indices. New references are interned by canonical path, never by machine path, source offset or hashCode.
 */
class KernelWriter(private val sdk: String, private val base: KernelReader? = null) {
    init {
        require(sdk.matches(Regex("[0-9a-f]{10}([0-9a-f]{30})?"))) { "Invalid SDK revision" }
        require(base == null || base.sdk == "0000000000" || base.sdk == sdk.take(10)) { "Host uses a different SDK" }
    }

    /**
     * Publish a component with stable source URIs. No declaration or implementation is re-emitted. Canonical library
     * names are relocated together with their source records. A literal with the same spelling keeps its original
     * value.
     */
    fun relocate(uris: Map<String, String>): ByteArray {
        val component = requireNotNull(base) { "Relocation needs an existing component" }
        val table = component.sources.map { uris[it] ?: it }
        require(table.size == table.toSet().size && uris.keys.all { it in component.sources }) {
            "Missing source or conflicting Kernel URIs"
        }
        val changes = uris.filter { (before, after) -> before != after }
        if (changes.isEmpty()) return component.bytes.copyOf()
        val result =
            Encoder(sdk.take(10), component, emptyList(), emptyList(), changes).encode(emptyList(), component.main)
        check(component.bytes.contentEqualsRange(result, component.sections[0])) {
            "Changed library bytes during relocation"
        }
        return result
    }

    fun encode(
        libraries: List<Node>,
        sources: List<KernelSource>,
        main: Ref?,
        metadata: List<KernelMetadata> = emptyList()
    ): ByteArray = Encoder(sdk.take(10), base, sources, metadata).encode(libraries, main)

    /** Package imports can be published in one pass. File-backed canonical names need the literal-aware pass. */
    internal fun writePortable(
        file: File, libraries: List<Node>, sources: List<KernelSource>, main: Ref?, paths: Map<String, String>
    ): Boolean {
        val host = requireNotNull(base)
        if (paths.keys.any { it in host.stringIndex }) return false
        val all = (host.sources + sources.map { it.uri }).distinct().map { paths[it] ?: it }
        require(all.distinct().size == all.size) { "Conflicting Kernel source URI" }
        Encoder(sdk.take(10), host, sources, emptyList(), paths, host).writeComponent(libraries, main, file)
        return true
    }

    /** The module index connects shared platform constants to the next build. */
    internal fun writeModule(
        file: File,
        libraries: List<Node>,
        sources: List<KernelSource>,
        main: Ref?
    ): Map<Node, Int> {
        require(base == null)
        val encoder = Encoder(sdk.take(10), null, sources, emptyList())
        file.writeBytes(encoder.encode(libraries, main))
        return encoder.constants
    }

    fun write(
        file: File,
        libraries: List<Node>,
        sources: List<KernelSource>,
        main: Ref?,
        metadata: List<KernelMetadata> = emptyList()
    ) {
        file.writeBytes(encode(libraries, sources, main, metadata))
    }
}

private fun ByteArray.contentEqualsRange(other: ByteArray, end: Int) =
    java.util.Arrays.equals(this, 18, end, other, 18, end)

private class Encoder(
    private val sdk: String,
    private val base: KernelReader?,
    sources: List<KernelSource>,
    private val metadata: List<KernelMetadata>,
    private val relocations: Map<String, String> = emptyMap(),
    private val prefix: KernelReader? = null
) : Output(if (prefix == null) 32768 else prefix.bytes.size + 1024 * 1024) {
    private val annotated = metadata.map { it.target }.toSet()
    private val locations = mutableMapOf<Node, Int>()
    private val sourceData = sources.associateBy { it.uri }
    private val uris = linkedMapOf<String, Int>()
    private val used = sortedSetOf<Int>()
    private val strings = linkedMapOf<String, Int>()
    private val names = linkedMapOf<Ref, Int>()
    val constants = linkedMapOf<Node, Int>()
    private val offsets = mutableListOf<Int>()
    private val sections = IntArray(8)
    private val oldConstants = base?.constantOffsets?.size ?: 0
    private val variables = mutableMapOf<Node, Pair<Int, Int>>()
    private var depth = 0
    private var labels = mutableListOf<Node>()

    init {
        if (base != null) {
            base.sources.forEachIndexed { i, s -> uris[s] = i }
            if (prefix == null) {
                base.strings.forEachIndexed { i, s -> strings[s] = i }
                base.names.forEachIndexed { i, s -> names[s] = i }
            }
            check(
                (prefix?.stringIndex ?: strings).size == base.strings.size &&
                    (prefix?.nameIndex ?: names).size == base.names.size && uris.size == base.sources.size) {
                    "Host has duplicate strings, canonical names or URIs"
                }
        } else strings[""] = 0
    }

    private fun stringIndex(s: String): Int =
        prefix?.stringIndex?.get(s) ?: strings.getOrPut(s) { strings.size + (prefix?.strings?.size ?: 0) }

    private fun string(s: String) = u(stringIndex(s))

    private fun reference(r: Ref?) {
        if (r == null) u(0) else u(index(r) + 1)
    }

    private fun index(r: Ref): Int {
        prefix?.nameIndex?.get(r)?.let { return it }
        names[r]?.let {
            return it
        }
        r.parent?.let { index(it) }
        val next = names.size + (prefix?.names?.size ?: 0)
        names[r] = next
        return next
    }

    fun encode(libraries: List<Node>, main: Ref?): ByteArray {
        writeComponent(libraries, main)
        return toByteArray()
    }

    fun writeComponent(libraries: List<Node>, main: Ref?, output: File? = null) {
        val ids = libraries.map { it.ref() }
        require(ids.size == ids.toSet().size && ids.none { base?.libraries?.containsKey(it) == true }) {
            "Duplicate Kernel library"
        }
        fixed(Kind.MAGIC)
        fixed(Kind.VERSION)
        write(sdk.encodeToByteArray())
        if (base != null) {
            require(base.problems.isEmpty()) { "Invalid host: ${base.problems.first()}" }
            // Library, variable and metadata offsets in the host are absolute.
            write(base.bytes, 18, base.sections[0] - 18)
            offsets.addAll(base.offsets.dropLast(1))
        } else u(0)
        val entry = if (main == null) 0 else index(main) + 1
        for (lib in libraries) {
            require(lib.kind == Library)
            offsets.add(pos)
            used.clear()
            writeTree(lib)
        }
        offsets.add(pos)
        writeSources()
        writeConstants()
        sections[3] = pos
        u(names.size + (prefix?.names?.size ?: 0))
        if (prefix != null) write(prefix.bytes, prefix.nameStart, prefix.nameEnd - prefix.nameStart)
        val relocated = if (prefix == null) relocateNameAtoms() else emptyMap()
        for (key in names.keys) {
            reference(key.parent)
            string(if (key.name in relocated) key.name else relocations[key.name] ?: key.name)
        }
        alignment()
        sections[4] = pos
        writeMetadata()
        sections[6] = pos
        u(strings.size + (prefix?.strings?.size ?: 0))
        if (prefix != null)
            write(prefix.bytes, prefix.stringIndexStart, prefix.stringDataStart - prefix.stringIndexStart)
        val encoded = strings.keys.map { encodeString(relocated[it] ?: it) }
        val original = if (prefix == null) 0 else prefix.stringDataEnd - prefix.stringDataStart
        var length = original
        for (s in encoded) {
            length += s.size
            u(length)
        }
        if (prefix != null) write(prefix.bytes, prefix.stringDataStart, original)
        encoded.forEach { write(it) }
        sections[7] = pos
        alignment((offsets.size + 11) * 4)
        sections.forEach(::fixed)
        fixed(entry)
        offsets.forEach(::fixed)
        fixed(offsets.size - 1)
        fixed(pos + 4)
        if (output != null) output.outputStream().use { writeTo(it) }
    }

    // Source paths and literal values can share an atom. Only in that case
    // must the canonical name get a new string index. Reuse the previous index
    // for an ordinary file URI, so no stale build path remains in the pool.
    private fun relocateNameAtoms(): Map<String, String> {
        if (base == null || relocations.isEmpty()) return emptyMap()
        val remap = relocations.filter { (from, to) -> Ref(from) in names && to !in strings }.toMutableMap()
        for (from in relocations.keys) {
            require(Ref(from) !in names || Ref(relocations.getValue(from)) !in names) {
                "Library URI collision for $from"
            }
        }
        if (remap.isEmpty()) return emptyMap()
        fun literal(n: Node) {
            if (n.kind == StringLiteral || n.kind == StringConstant) remap.remove(n.string("value"))
        }
        for (id in base.libraries.keys) base.load(id).visit(::literal)
        for (index in 0 until base.constantCount) literal(base.constant(index))
        return remap
    }

    private fun writeMetadata() {
        if (base != null && metadata.isEmpty()) {
            sections[5] = pos + (base.sections[5] - base.sections[4])
            write(base.bytes, base.sections[4], base.sections[6] - base.sections[4])
            return
        }
        val groups = linkedMapOf<String, MutableMap<Int, Int>>()
        if (base != null) {
            // Payload offsets are relative to this section, independent of
            // the sizes of newly linked libraries and their constants.
            write(base.bytes, base.sections[4], base.sections[5] - base.sections[4])
            for (section in base.metadata) groups[section.tag] = section.entries.toMutableMap()
        }
        for ((tag, target, payload) in metadata) {
            require(tag.isNotBlank() && payload.isNotEmpty()) { "Expected a metadata repository and a payload" }
            val at = locations[target] ?: error("Metadata target was not written: $target")
            val entries = groups.getOrPut(tag) { linkedMapOf() }
            require(entries.put(at, pos - sections[4]) == null) { "Duplicate metadata for $tag at $at" }
            write(payload)
        }
        sections[5] = pos
        for ((tag, entries) in groups) {
            fixed(stringIndex(tag))
            for ((at, payload) in entries.toSortedMap()) {
                fixed(at)
                fixed(payload)
            }
            fixed(entries.size)
        }
        fixed(groups.size)
    }

    private fun writeSources() {
        sections[0] = pos
        val starts = mutableListOf<Int>()
        fixed(uris.size)
        val previous = base?.sources?.size ?: 0
        for ((uri, i) in uris) {
            starts.add(pos)
            var data = sourceData[uri]
            if (base != null && i < previous && relocations.isNotEmpty() &&
                (uri in relocations || base.importUri(i) in relocations)) data = base.source(i)
            else if (base != null && i < previous) {
                val originalStart = base.sourceOffsets[i]
                val originalEnd = base.sourceOffsets.getOrNull(i + 1) ?: (base.sections[1] - previous * 4)
                if (data == null || data.bytes.isEmpty() || base.source(i).bytes.isNotEmpty()) {
                    write(base.bytes, originalStart, originalEnd - originalStart)
                    continue
                }
            }
            text(relocations[uri] ?: uri)
            bytes(data?.bytes ?: byteArrayOf())
            val lines = data?.lines ?: intArrayOf()
            u(lines.size)
            var last = 0
            for (offset in lines) {
                u(offset - last)
                last = offset
            }
            val imported = data?.importUri.orEmpty()
            text(relocations[imported] ?: imported)
            val coverage = data?.coverage.orEmpty()
            u(coverage.size)
            coverage.forEach(::reference)
        }
        starts.forEach(::fixed)
    }

    private fun constant(n: Node): Int {
        constants[n]?.let {
            return it
        }
        require(n.kind.constant) { "Not a Kernel constant: $n" }
        fun walk(t: Node) {
            t.forEachChild { if (it.kind.constant) constant(it) else walk(it) }
        }
        walk(n)
        val id = oldConstants + constants.size
        constants[n] = id
        return id
    }

    private fun writeConstants() {
        sections[1] = pos
        val starts = mutableListOf<Int>()
        u(oldConstants + constants.size)
        if (base != null && oldConstants > 0) {
            val begin = base.sections[1] + base.constantOffsets[0]
            val delta = pos - sections[1] - base.constantOffsets[0]
            for (offset in base.constantOffsets) starts += offset + delta
            write(base.bytes, begin, base.sections[2] - begin)
        }
        for (t in constants.keys) {
            starts += pos - sections[1]
            write(t.kind.tag - 256)
            writeTree(t)
        }
        sections[2] = pos
        starts.forEach(::fixed)
        fixed(starts.size)
    }

    private fun value(field: WireField, item: Any?) {
        when (field.type) {
            "b" -> {
                val byte = (item as? Int) ?: 0
                require(byte in 0..255)
                write(byte)
            }
            "o" -> u(((item as? Int) ?: -1) + 1)
            "u" -> u((item as? Int) ?: 0)
            "s" -> string(item as? String ?: "")
            "t" -> text(item as String)
            "p" -> {
                val ix = uris.getOrPut(item as String) { uris.size }
                if (ix != 0) used.add(ix)
                u(ix)
            }
            "n" -> {
                val name = item as DartName
                string(name.text)
                if (name.library != null) reference(name.library)
            }
            "r" -> reference(item as Ref)
            "z" -> reference(item as Ref?)
            "f" -> double(item as Double)
            "c" -> u(constant(item as Node))
            "l" -> u(labels.indexOf(item as Node).also { check(it >= 0) { "Unbound break label" } })
            "v" -> {
                val (offset, slot) = variables[item as Node] ?: error("Unbound variable $item")
                u(offset)
                u(slot)
            }
            else -> {
                val n = item as Node
                require(if (field.embedded != null) n.kind == field.embedded else n.kind.tag in 2..163) {
                    "Invalid ${field.name}: $n"
                }
                writeTree(n)
            }
        }
    }

    private fun writeTree(n: Node) {
        val begin = pos
        val kind = n.kind
        if (metadata.isNotEmpty() && n in annotated) {
            require(!kind.constant && kind !in setOf(Catch, VariableDeclaration, MapEntry)) {
                "Invalid metadata target $kind"
            }
            check(locations.put(n, begin) == null) { "Ambiguous metadata target $n" }
        }
        if (kind.tag in 2..163) write(kind.tag)
        if (kind == Field || kind == Constructor || kind == Procedure) {
            variables.clear()
            depth = 0
        }
        val entryDepth = depth
        val outerLabels = labels
        if (kind == FunctionNode) labels = mutableListOf()
        if (kind == LabeledStatement) labels.add(n)
        var classIndex: IntArray? = null
        var procedureIndex: IntArray? = null
        for (field in kind.fields) {
            val item = n.data[field.index]
            if (field.optional) {
                if (item == null) {
                    write(0)
                    continue
                }
                write(1)
            }
            if (field.list) {
                val children = (item as List<*>?).orEmpty()
                val table =
                    if ((kind == Library || kind == Class) && (field.name == "classes" || field.name == "procedures"))
                        IntArray(children.size + 1)
                    else null
                u(children.size)
                for ((i, part) in children.withIndex()) {
                    if (table != null) table[i] = pos
                    value(field, part)
                }
                if (table != null) {
                    table[children.size] = pos
                    if (field.name == "classes") classIndex = table else procedureIndex = table
                }
            } else {
                if (item == null && field.type in setOf("x", "n", "v", "r", "c", "p"))
                    error("Missing $kind.${field.name}")
                value(field, item)
                if (kind == Constructor && field.name == "function") {
                    val fn = n.child("function")
                    depth = fn.int("count") + if (fn["thisVariable"] == null) 0 else 1
                }
            }
        }
        if (kind.variable) variables[n] = begin to depth++
        if (kind.scope) depth = entryDepth
        if (kind == LabeledStatement) labels.removeAt(labels.lastIndex)
        if (kind == FunctionNode) labels = outerLabels
        if (kind == Library) {
            val start = pos
            u(used.size)
            used.forEach(::u)
            fixed(start)
            writeIndex(classIndex!!)
        }
        if (procedureIndex != null) writeIndex(procedureIndex)
    }

    private fun writeIndex(index: IntArray) {
        index.forEach(::fixed)
        fixed(index.lastIndex)
    }
}
