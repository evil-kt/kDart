package dev.evilkt.kdart.kernel

import dev.evilkt.kdart.kernel.Kind.*
import java.io.File

/**
 * Indexed, single-component Kernel reader. Libraries, constants and source texts are decoded on demand. The canonical paths
 * also identify symbols not included in a partial component.
 */
class KernelReader internal constructor(
    internal val bytes: ByteArray,
    expectedSdk: String? = null,
    internal val prefix: KernelReader? = null
) {
    constructor(file: File, expectedSdk: String? = null) : this(file.readBytes(), expectedSdk)

    companion object {
        /**
         * frontend_server can concatenate several independently indexed components. Their offsets are relative to their own
         * headers.
         */
        fun components(file: File, expectedSdk: String? = null): Sequence<KernelReader> = sequence {
            val ranges = mutableListOf<Pair<Long, Int>>()
            java.io.RandomAccessFile(file, "r").use { input ->
                var end = input.length()
                require(end > 0) { "Empty Kernel file" }
                while (end > 0) {
                    require(end >= 64 && end % 8 == 0L) { "Invalid Kernel component boundary at $end" }
                    input.seek(end - 4)
                    val n = input.readInt()
                    require(n >= 64 && n <= end && n % 8 == 0) { "Invalid Kernel component size $n at $end" }
                    end -= n
                    ranges.add(end to n)
                }
            }
            // Open/close per range so a short-circuiting sequence consumer
            // cannot hold open the tester output on Windows.
            for ((start, count) in ranges.asReversed()) {
                val part = ByteArray(count)
                java.io.RandomAccessFile(file, "r").use { input ->
                    input.seek(start)
                    input.readFully(part)
                }
                yield(KernelReader(part, expectedSdk))
            }
        }
    }

    val sdk: String
    val main: Ref?
    val problems: List<String>
    internal val offsets: IntArray
    internal val sections: IntArray
    internal val stringIndexStart: Int
    internal val stringDataStart: Int
    internal val stringDataEnd: Int
    internal val nameStart: Int
    internal val nameEnd: Int
    internal val strings: List<String>
    internal val names: List<Ref>
    internal val nameIndex by lazy { names.withIndex().associate { it.value to it.index } }
    internal val stringIndex by lazy { strings.withIndex().associate { it.value to it.index } }
    internal val sourceOffsets: IntArray
    internal val constantOffsets: IntArray
    internal val constants: Array<Node?>
    private val resolving: BooleanArray
    val sources: List<String>
    val libraries: Map<Ref, Int>
    private val loaded = mutableMapOf<Ref, Node>()
    val metadata: List<Metadata>
    val constantCount
        get() = constantOffsets.size

    private val payloadOffsets by lazy { metadata.flatMap { it.entries.values }.distinct().sorted() }

    /**
     * Kernel permits private SDK/plugin schemas. Expose the payload without guessing its encoding. Offsets in the mapping
     * are section-relative.
     */
    fun metadataPayload(repository: String, nodeOffset: Int): ByteArray? {
        val section = metadata.singleOrNull { it.tag == repository } ?: return null
        val start = section.entries[nodeOffset] ?: return null
        val end = payloadOffsets.getOrNull(payloadOffsets.binarySearch(start) + 1) ?: (sections[5] - sections[4])
        require(start in 0..end && end <= sections[5] - sections[4])
        return bytes.copyOfRange(sections[4] + start, sections[4] + end)
    }

    /**
     * Payloads belong to SDK-specific metadata repositories. Offsets relative to the metadata section are preserved when
     * attaching new libraries.
     */
    data class Metadata(val tag: String, val entries: Map<Int, Int>)

    init {
        require(bytes.size >= 64 && bytes.size % 8 == 0) { "Truncated or unaligned Kernel file" }
        val input = Input(bytes)
        require(input.fixed() == Kind.MAGIC) { "Invalid Kernel magic" }
        val version = input.fixed()
        require(version == Kind.VERSION) { "Unsupported Kernel format $version, expected ${Kind.VERSION}" }
        sdk = String(bytes, 8, 10, Charsets.US_ASCII)
        if (expectedSdk != null) require(sdk == expectedSdk.take(10)) { "Kernel SDK $sdk does not match $expectedSdk" }
        input.pos = 18
        problems = List(input.count()) { input.text() }
        input.pos = bytes.size - 8
        val size = input.fixed()
        require(input.fixed() == bytes.size && size in 0..(bytes.size / 4 - 12)) {
            "Invalid Kernel component size or library count"
        }
        input.pos = bytes.size - (12 + size) * 4
        sections = IntArray(8) { input.fixed() }
        require(sections.all { it in 19..bytes.size } && (1..7).all { sections[it - 1] <= sections[it] }) {
            "Invalid Kernel sections"
        }
        val entry = input.fixed()
        offsets = IntArray(size + 1) { input.fixed() }
        require(offsets.last() == sections[0] && (1..size).all { offsets[it - 1] < offsets[it] }) {
            "Invalid library index"
        }
        // A live reader may reuse only a byte-identical prefix. Check library boundaries
        // and both pools in the file that was actually written, before decoding any node.
        fun matches(base: KernelReader, from: Int, end: Int, start: Int) {
            require(java.util.Arrays.equals(base.bytes, from, end, bytes, start, start + end - from)) {
                "Unexpected Kernel host bytes at $start"
            }
        }
        if (prefix != null) {
            require(offsets.size >= prefix.offsets.size &&
                prefix.offsets.indices.all { offsets[it] == prefix.offsets[it] }) { "Invalid host library index" }
            matches(prefix, 18, prefix.sections[0], 18)
        }
        input.pos = sections[6]
        val stringCount = input.count()
        stringIndexStart = input.pos
        val reusedStrings = prefix?.strings?.size ?: 0
        require(stringCount >= reusedStrings)
        if (prefix != null) {
            matches(prefix, prefix.stringIndexStart, prefix.stringDataStart, input.pos)
            input.pos += prefix.stringDataStart - prefix.stringIndexStart
        }
        val ends = IntArray(stringCount - reusedStrings) { input.u() }
        stringDataStart = input.pos
        val reusedBytes = if (prefix == null) 0 else prefix.stringDataEnd - prefix.stringDataStart
        if (prefix != null) matches(prefix, prefix.stringDataStart, prefix.stringDataEnd, stringDataStart)
        stringDataEnd = stringDataStart + (ends.lastOrNull() ?: reusedBytes)
        require(stringDataEnd in stringDataStart..sections[7])
        strings = buildList(stringCount) {
            if (prefix != null) addAll(prefix.strings)
            for (i in ends.indices) {
                val from = if (i == 0) reusedBytes else ends[i - 1]
                require(ends[i] in from..(sections[7] - stringDataStart)) { "Bad string index $i" }
                add(decodeString(bytes, stringDataStart + from, ends[i] - from))
            }
        }
        input.pos = sections[3]
        val nameCount = input.count()
        nameStart = input.pos
        require(nameCount >= (prefix?.names?.size ?: 0))
        names = buildList(nameCount) {
            if (prefix != null) {
                matches(prefix, prefix.nameStart, prefix.nameEnd, input.pos)
                input.pos += prefix.nameEnd - prefix.nameStart
                addAll(prefix.names)
            }
            repeat(nameCount - this.size) {
                val parent = input.u()
                require(parent <= this.size) { "Invalid canonical parent $parent" }
                add(Ref(if (parent == 0) null else get(parent - 1), strings[input.u()]))
            }
        }
        nameEnd = input.pos
        require(nameEnd <= sections[4])
        main = if (entry == 0) null else names[entry - 1]
        input.pos = sections[0]
        val n = input.fixed()
        require(n in 0..(sections[1] - sections[0]) / 4) { "Bad source index" }
        input.pos = sections[1] - n * 4
        sourceOffsets = IntArray(n) { input.fixed() }
        sources =
            List(n) {
                input.pos = sourceOffsets[it]
                input.text()
            }
        input.pos = sections[2]
        val count = (sections[3] - sections[2] - 4) / 4
        constantOffsets = IntArray(count) { input.fixed() }
        require(input.fixed() == count) { "Bad constant index" }
        if (prefix != null && prefix.constantCount > 0) {
            input.pos = sections[1]
            require(input.count() == count && count >= prefix.constantCount)
            val oldStart = prefix.sections[1] + prefix.constantOffsets.first()
            val shift = input.pos - sections[1] - prefix.constantOffsets.first()
            require(prefix.constantOffsets.indices.all { constantOffsets[it] == prefix.constantOffsets[it] + shift }) {
                "Invalid host constant index"
            }
            val end = constantOffsets.getOrNull(prefix.constantCount)?.let { sections[1] + it } ?: sections[2]
            require(end - input.pos == prefix.sections[2] - oldStart) { "Invalid host constant size" }
            matches(prefix, oldStart, prefix.sections[2], input.pos)
        }
        constants = arrayOfNulls(count)
        resolving = BooleanArray(count)
        libraries = buildMap {
            for (i in 0 until size) {
                input.pos = offsets[i]
                input.u8()
                input.u()
                input.u()
                val name = names[input.u() - 1]
                require(name.parent == null && put(name, i) == null) { "Invalid or duplicate library $name" }
            }
        }
        input.pos = sections[6] - 4
        val repositories = input.fixed()
        metadata =
            buildList {
                var end = sections[6] - 4
                require(repositories in 0..(sections[6] - sections[5]) / 8) { "Bad metadata repository count" }
                repeat(repositories) {
                    input.pos = end - 4
                    val pairs = input.fixed()
                    require(pairs in 0..(end - sections[5] - 8) / 8) { "Invalid metadata section" }
                    end -= 8 + pairs * 8
                    input.pos = end
                    val tag = strings[input.fixed()]
                    val entries = buildMap {
                        repeat(pairs) {
                            val node = input.fixed()
                            val payload = input.fixed()
                            require(node in 0 until sections[4] && payload in 0..(sections[5] - sections[4])) {
                                "Invalid metadata mapping for $tag"
                            }
                            require(put(node, payload) == null) { "Duplicate metadata for $tag at $node" }
                        }
                    }
                    add(Metadata(tag, entries))
                }
            }
                .asReversed()
    }

    /** Skip source bytes and line offsets when only a relocated import needs checking. */
    internal fun importUri(index: Int): String {
        val input = Input(bytes, sourceOffsets[index])
        repeat(2) {
            val size = input.count()
            input.pos += size
        }
        repeat(input.count()) { input.u() }
        return input.text()
    }

    fun source(index: Int): KernelSource {
        val input = Input(bytes, sourceOffsets[index])
        val uri = input.text()
        val length = input.count()
        val data = bytes.copyOfRange(input.pos, input.pos + length)
        input.pos += length
        var at = 0
        val lines =
            IntArray(input.count()) {
                at += input.u()
                at
            }
        val importUri = input.text()
        val coverage = List(input.count()) { names[input.u() - 1] }
        return KernelSource(uri, data, lines, importUri, coverage)
    }

    fun constant(index: Int): Node {
        constants[index]?.let {
            return it
        }
        check(!resolving[index]) { "Recursive Kernel constant $index" }
        resolving[index] = true
        val cursor = Cursor(this, sections[1] + constantOffsets[index])
        val result = cursor.read(Kind.byTag(256 + cursor.u8()))
        result.binaryOffset = sections[1] + constantOffsets[index]
        check(
            cursor.pos ==
                if (index + 1 == constantOffsets.size) sections[2] else sections[1] + constantOffsets[index + 1]) {
                "Invalid size of constant $index (${result.kind})"
            }
        resolving[index] = false
        constants[index] = result
        return result
    }

    fun load(name: Ref): Node =
        loaded.getOrPut(name) {
            val i = libraries[name] ?: error("Missing Kernel library $name")
            val cursor = Cursor(this, offsets[i])
            try {
                val lib = cursor.read(Library)
                check(cursor.pos == offsets[i + 1]) { "Expected end ${offsets[i+1]}, found ${cursor.pos}" }
                lib
            } catch (ex: RuntimeException) {
                throw IllegalStateException(
                    "In Kernel library $name at byte ${cursor.pos} reading ${cursor.last}: ${ex.message}", ex)
            }
        }

    fun load(uri: String) = load(Ref(uri))

    fun fileUri(name: Ref): String {
        val input = Input(bytes, offsets[libraries.getValue(name)])
        input.u8()
        input.u()
        input.u()
        input.u()
        input.u()
        return sources[input.u()]
    }

    /** Check all reachable and unreferenced sections, even bodies never called by the program. */
    fun validate() {
        libraries.keys.forEach { load(it) }
        constants.indices.forEach { constant(it) }
        sources.indices.forEach { source(it) }
    }
}

private class Cursor(val file: KernelReader, start: Int) : Input(file.bytes, start) {
    var last = ""
    private val variables = mutableMapOf<Int, Pair<Node, Int>>()
    private var depth = 0
    private var labels = mutableListOf<Node>()

    private fun string() = file.strings[u()]

    private fun reference() = file.names[u() - 1]

    private fun value(field: WireField, special: Int): Any? =
        when (field.type) {
            "x" -> read()
            "r" -> reference()
            "z" -> u().let { if (it == 0) null else file.names[it - 1] }
            "p" -> file.sources[u()]
            "o" -> u() - 1
            "c" -> file.constant(u())
            "b" -> u8()
            "s" -> string()
            "t" -> text()
            "u" -> u()
            "f" -> double()
            "n" -> string().let { DartName(it, if (it.startsWith('_')) reference() else null) }
            "l" -> labels[u()]
            "v" -> {
                val offset = u()
                val index = if (special < 0) u() else special
                val (variable, slot) = variables[offset] ?: error("Missing Kernel local variable at $offset")
                check(index == slot) { "Local reference at $offset points to slot $index, expected $slot" }
                variable
            }
            else -> read(field.embedded!!)
        }

    fun read(embedded: Kind? = null): Node {
        val begin = pos
        val tag = embedded?.tag ?: u8()
        if (tag in 240..247) {
            val i = tag - 243
            return node(
                    if (i < 0) NegativeIntLiteral else PositiveIntLiteral, "at" to u() - 1, "value" to kotlin.math.abs(i))
                .also { it.binaryOffset = begin }
        }
        val special = if (tag in 224..239) tag and 7 else -1
        val kind =
            embedded
                ?: when (tag) {
                    in 224..231 -> VariableGet
                    in 232..239 -> VariableSet
                    else -> Kind.byTag(tag)
                }
        val obj = Node(kind)
        obj.binaryOffset = begin
        if (kind == Field || kind == Procedure || kind == Constructor) {
            variables.clear()
            depth = 0
        }
        val entryDepth = depth
        val previousLabels = labels
        if (kind == FunctionNode) labels = mutableListOf()
        if (kind == LabeledStatement) labels.add(obj)
        var classes: IntArray? = null
        var procedures: IntArray? = null
        for (field in kind.fields) {
            if (kind == VariableGet && special >= 0 && field.name == "promoted") continue
            if (field.optional) {
                val present = u8()
                if (present == 0) continue
                check(present == 1) { "Bad option $present in $kind.${field.name}" }
            }
            if (field.list) {
                val length = count()
                val offsets =
                    if ((kind == Class || kind == Library) && (field.name == "classes" || field.name == "procedures"))
                        IntArray(length + 1)
                    else null
                obj.data[field.index] =
                    if (length == 0) emptyList<Any>()
                    else
                        List(length) { i ->
                            if (offsets != null) offsets[i] = pos
                            value(field, -1)
                        }
                if (offsets != null) {
                    offsets[length] = pos
                    if (field.name == "classes") classes = offsets else procedures = offsets
                }
            } else {
                if (field.name == "name") last = "${kind.name} ${pos}"
                obj.data[field.index] = value(field, special)
                if (kind == Constructor && field.name == "function") {
                    val fn = obj.child("function")
                    depth = fn.int("count") + if (fn["thisVariable"] == null) 0 else 1
                }
            }
        }
        if (kind.variable) variables[begin] = obj to depth++
        if (kind.scope) depth = entryDepth
        if (kind == LabeledStatement) labels.removeAt(labels.lastIndex)
        if (kind == FunctionNode) labels = previousLabels
        if (kind == Library) {
            val sourceIndex = pos
            repeat(count()) { u() }
            check(fixed() == sourceIndex) { "Bad library source index" }
            readIndex(classes!!)
        }
        if (procedures != null) readIndex(procedures)
        return obj
    }

    private fun readIndex(offsets: IntArray) {
        for (v in offsets) check(fixed() == v) { "Bad class or procedure offset, expected $v" }
        check(fixed() == offsets.lastIndex) { "Bad class or procedure count" }
    }
}
