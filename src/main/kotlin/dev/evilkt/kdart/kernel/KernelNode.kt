package dev.evilkt.kdart.kernel

/** A name's parent, including the privacy library for private members, is part of its identity. */
data class Ref(val parent: Ref?, val name: String) {
    constructor(uri: String) : this(null, uri)

    val library: Ref
        get() = parent?.library ?: this

    fun child(name: String) = Ref(this, name)

    fun member(group: String, name: String, privacy: Ref = library): Ref {
        val prefix = child("@$group")
        return (if (name.startsWith('_')) prefix.child(privacy.name) else prefix).child(name)
    }

    override fun toString(): String = if (parent == null) name else "$parent::$name"
}

data class DartName(val text: String, val library: Ref? = null) {
    init {
        require(text.startsWith('_') == (library != null)) { "Invalid privacy qualifier for $text" }
    }

    override fun toString() = text
}

/**
 * Nodes use identity semantics. Uses of variables and labels point at their declarations, never at a serialized byte
 * position. Only the writer computes those positions. The field schema is shared with the binary reader.
 */
class Node(val kind: Kind) {
    /** Offset in the original component, for querying repository metadata. Newly built or copied trees have none. */
    var binaryOffset: Int = -1
        internal set

    internal val data = arrayOfNulls<Any>(kind.fields.size)

    operator fun get(key: String): Any? = kind.indexes[key]?.let { data[it] }

    operator fun set(key: String, value: Any?) {
        val index = kind.indexes[key] ?: error("$kind has no field $key")
        data[index] = value
    }

    fun string(key: String) = this[key] as? String ?: error("Missing $kind.$key")

    fun int(key: String, fallback: Int = 0) = this[key] as? Int ?: fallback

    fun ref(key: String = "ref") = this[key] as? Ref ?: error("Missing $kind.$key reference")

    fun child(key: String) = this[key] as? Node ?: error("Missing $kind.$key node")

    fun opt(key: String) = this[key] as? Node

    @Suppress("UNCHECKED_CAST") fun nodes(key: String): List<Node> = this[key] as? List<Node> ?: emptyList()

    @Suppress("UNCHECKED_CAST") fun refs(key: String): List<Ref> = this[key] as? List<Ref> ?: emptyList()

    val name: String
        get() = this["name"]?.toString().orEmpty()

    val flags
        get() = int("flags")

    fun flag(bit: Int) = flags and bit != 0

    fun addFlag(bit: Int) {
        this["flags"] = flags or bit
    }

    fun copy(vararg replace: Pair<String, Any?>): Node =
        Node(kind).also { result ->
            data.copyInto(result.data)
            for ((key, value) in replace) result[key] = value
        }

    fun at(offset: Int): Node {
        if (kind.indexes.containsKey("at") && int("at", -1) < 0) this["at"] = offset
        return this
    }

    fun forEachChild(visit: (Node) -> Unit) {
        for (field in kind.fields) {
            if (field.type == "v" || field.type == "l") continue
            when (val entry = data[field.index]) {
                is Node -> visit(entry)
                is List<*> -> for (e in entry) if (e is Node) visit(e)
            }
        }
    }

    fun visit(visit: (Node) -> Unit) {
        visit(this)
        forEachChild { it.visit(visit) }
    }

    override fun toString(): String =
        when (kind) {
            Kind.SimpleInterfaceType,
            Kind.InterfaceType,
            Kind.ExtensionType ->
                ref().name +
                    (if (nodes("types").isEmpty()) "" else nodes("types").joinToString(prefix = "<", postfix = ">")) +
                    if (int("nullability") == 1) "?" else ""
            Kind.TypeParameterType -> "T${int("index")}"
            Kind.FunctionType,
            Kind.SimpleFunctionType -> "${nodes("positional")} -> ${this["result"]}"
            else -> this["ref"]?.toString() ?: "$kind $name"
        }
}

fun node(kind: Kind, vararg fields: Pair<String, Any?>): Node =
    Node(kind).also { n -> for ((key, value) in fields) n[key] = value }

data class KernelSource(
    val uri: String,
    val bytes: ByteArray,
    val lines: IntArray,
    val importUri: String,
    val coverage: List<Ref> = emptyList()
) {
    companion object {
        fun fromText(uri: String, text: String, importUri: String) =
            KernelSource(
                uri,
                text.encodeToByteArray(),
                (listOf(0) + text.indices.filter { text[it] == '\n' }.map { it + 1 }).toIntArray(),
                importUri)
    }
}
