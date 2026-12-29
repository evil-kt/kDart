package dev.evilkt.kdart.kernel

import dev.evilkt.kdart.kernel.Kind.*

const val NON_NULL = 2
const val NULLABLE = 1
internal val dynamicType = Node(DynamicType)
internal val voidType = Node(VoidType)
internal val nullType = Node(NullType)
internal val neverType = node(NeverType, "nullability" to NON_NULL)
internal val core = Ref("dart:core")
internal val async = Ref("dart:async")
internal val numType = builtin("num")
internal val intType = builtin("int")
internal val doubleType = builtin("double")
internal val boolType = builtin("bool")
internal val stringType = builtin("String")
internal val objectType = builtin("Object")
internal val objectNullable = objectType.nullable()

internal fun builtin(name: String, vararg types: Node): Node = interfaceType(core.child(name), types.toList())

internal fun Node.thisType(): Node =
    interfaceType(
        ref(),
        parameters.mapIndexed { index, p ->
            val bound = p.child("bound")
            node(TypeParameterType, "index" to index, "nullability" to if (bound.nullability == NON_NULL) NON_NULL else 0)
        })

internal fun future(type: Node): Node = interfaceType(async.child("Future"), listOf(type))

internal fun interfaceType(ref: Ref, args: List<Node> = emptyList(), n: Int = NON_NULL): Node =
    if (args.isEmpty()) node(SimpleInterfaceType, "ref" to ref, "nullability" to n)
    else node(InterfaceType, "ref" to ref, "types" to args, "nullability" to n)

internal fun functionType(
    pos: List<Node>,
    result: Node,
    n: Int = NON_NULL,
    required: Int = pos.size,
    named: List<Node> = emptyList(),
    params: List<Node> = emptyList()
): Node {
    if (named.isEmpty() && params.isEmpty() && required == pos.size)
        return node(SimpleFunctionType, "nullability" to n, "positional" to pos, "result" to result)
    return node(
        FunctionType,
        "nullability" to n,
        "parameters" to params,
        "count" to pos.size + named.size,
        "required" to required,
        "positional" to pos,
        "named" to named.sortedBy { it.name },
        "result" to result)
}

internal val Node.isFunction
    get() = kind == SimpleFunctionType || kind == FunctionType
internal val Node.isInterface
    get() = kind == SimpleInterfaceType || kind == InterfaceType
internal val Node.nullability
    get() =
        when (kind) {
            NullType,
            DynamicType,
            VoidType -> NULLABLE
            IntersectionType -> NON_NULL
            else -> int("nullability") // Binary zero is undetermined, not nullable.
        }
internal val Node.arguments
    get() = nodes("types")
internal val Node.type
    get() = child("type")
internal val Node.result
    get() = child("result")
internal val Node.function
    get() = child("function")
internal val Node.parameters
    get() = nodes("parameters")
internal val Node.positional
    get() = nodes("positional")
internal val Node.named
    get() = nodes("named")
internal val Node.vars
    get() = positional + named

internal fun Node.nullable(): Node =
    when {
        kind == NeverType -> nullType
        nullability == NULLABLE -> this
        else -> copy("nullability" to NULLABLE)
    }

internal fun Node.nonNull() =
    when {
        kind == NullType -> neverType
        "nullability" !in kind.indexes || nullability == NON_NULL -> this
        else -> copy("nullability" to NON_NULL)
    }

/**
 * Substitute the outermost binders. Inner structural parameters must keep their de Bruijn levels relative to the remaining
 * enclosing binders.
 */
internal fun Node.substitute(args: List<Node>): Node {
    if (args.isEmpty()) return this
    if (kind == TypeParameterType) {
        val i = int("index")
        val target = args.getOrNull(i) ?: return copy("index" to i - args.size)
        return when (nullability) {
            NULLABLE -> target.nullable()
            NON_NULL -> target.nonNull()
            else -> target
        }
    }
    if (kind !in typeContainers) return this
    val result = copy()
    for (field in kind.fields) {
        when (val value = data[field.index]) {
            is Node -> result.data[field.index] = value.substitute(args)
            is List<*> ->
                if (field.name != "annotations") result.data[field.index] = value.map { (it as Node).substitute(args) }
        }
    }
    return result
}

private val typeContainers =
    setOf(
        InterfaceType,
        ExtensionType,
        FunctionType,
        SimpleFunctionType,
        NamedType,
        TypeParameter,
        TypedefType,
        RecordType,
        FutureOrType,
        IntersectionType)

/** Substitute in one pass. A caller's argument can reference a binder at the same index as the callee's type parameter. */
internal fun Node.instantiate(types: List<Node>, owner: List<Node> = emptyList()): Node {
    if (parameters.isEmpty()) return substitute(owner)
    require(types.size == parameters.size) { "Expected ${parameters.size} type arguments to $this, got $types" }
    val arguments = owner + types
    return functionType(
        positional.map { it.substitute(arguments) },
        result.substitute(arguments),
        nullability,
        int("required"),
        named.map { it.substitute(arguments) })
}

internal fun Node.sameType(other: Node): Boolean {
    if (this === other) return true
    if (kind != other.kind) return false
    for (i in data.indices) {
        val a = data[i]
        val b = other.data[i]
        if (a === b) continue
        when {
            a is Node && b is Node -> if (!a.sameType(b)) return false
            a is List<*> && b is List<*> ->
                if (a.size != b.size || a.indices.any { !(a[it] as Node).sameType(b[it] as Node) }) return false
            a != b -> return false
        }
    }
    return true
}

internal fun Node.signature(): Node =
    functionType(
        positional.map { it.type },
        result,
        required = int("required"),
        named = named.map { node(NamedType, "name" to it.name, "type" to it.type, "flags" to if (it.flag(64)) 1 else 0) },
        params = parameters)

internal object Method {
    const val NORMAL = 0
    const val GETTER = 1
    const val SETTER = 2
    const val OPERATOR = 3
    const val FACTORY = 4
    const val STATIC = 1
    const val ABSTRACT = 2
    const val EXTERNAL = 4
    const val SYNTHETIC = 32
    const val SUPER = 2048
}

internal object Storage {
    const val FINAL = 1
    const val CONST = 2
    const val STATIC = 4
    const val LATE = 32
    const val ENUM = 256
}

internal object Param {
    const val FINAL = 1
    const val DEFAULT = 4
    const val INITIALIZER = 8
    const val REQUIRED = 64
}

internal val Node.isStatic
    get() =
        when (kind) {
            Field -> flag(Storage.STATIC)
            Procedure -> flag(Method.STATIC)
            else -> false
        }
internal val Node.isGetter
    get() = kind == Procedure && int("kind") == Method.GETTER
internal val Node.isSetter
    get() = kind == Procedure && int("kind") == Method.SETTER
internal val Node.isFactory
    get() = kind == Procedure && int("kind") == Method.FACTORY
internal val Node.getterType
    get() =
        when {
            kind == Field -> type
            isGetter -> function.result
            else -> function.signature()
        }

internal fun Node.accessRef(setter: Boolean = false): Ref =
    when (kind) {
        Field -> ref(if (setter) "setter" else "getter")
        else -> ref()
    }

internal val Node.origin: Ref?
    get() = if (kind == Procedure && int("stubKind") == 4) this["stub"] as? Ref else null

internal fun Node.fits(write: Boolean): Boolean =
    if (kind == Field) !write || this["setter"] != null else !isFactory && isSetter == write

/** Name resolution on the real Kernel graph, shared by imports and generated declarations. */
class KernelScope(val host: KernelReader) {
    private val additions = linkedMapOf<Ref, Node>()
    private val byName = mutableMapOf<Ref, Node>()
    private val indexed = mutableSetOf<Ref>()

    fun library(ref: Ref): Node = additions[ref] ?: host.load(ref)

    fun register(lib: Node) {
        require(lib.kind == Library && lib.ref() !in host.libraries && lib.ref() !in additions)
        additions[lib.ref()] = lib
    }

    fun define(n: Node) {
        fun store(key: Ref) {
            val prev = byName.putIfAbsent(key, n)
            require(prev == null || prev === n) { "Conflicting Kernel declarations for $key" }
        }
        store(n.ref())
        if (n.kind == Field) {
            store(n.ref("getter"))
            (n["setter"] as? Ref)?.let { store(it) }
        }
    }

    private fun ensure(lib: Ref) {
        if (lib in additions || !indexed.add(lib)) return
        val node = host.load(lib)
        fun index(owner: Node) {
            for (field in
                listOf("classes", "extensions", "extensionTypes", "typedefs", "procedures", "fields", "constructors")) {
                for (child in owner.nodes(field)) {
                    define(child)
                    if (child.kind == Class || child.kind == ExtensionTypeDeclaration) index(child)
                }
            }
        }
        index(node)
    }

    fun lookup(ref: Ref): Node? {
        if (ref.parent == null) return library(ref)
        ensure(ref.library)
        return byName[ref]
    }

    fun resolve(ref: Ref): Node = lookup(ref) ?: error("Unbound Kernel name $ref")

    fun exported(lib: Ref, name: String, accept: (Node) -> Boolean): Node? {
        val library = library(lib)
        for (ref in library.refs("exports")) {
            if (ref.name == name) {
                val n = lookup(ref) ?: continue
                if (accept(n)) return n
            }
        }
        return null
    }

    fun classifier(lib: Ref, name: String): Node? =
        lookup(lib.child(name))?.takeIf { it.kind == Class || it.kind == ExtensionTypeDeclaration }
            ?: exported(lib, name) { it.kind == Class || it.kind == ExtensionTypeDeclaration }

    fun klass(lib: Ref, name: String): Node = classifier(lib, name) ?: error("No type $name in $lib")

    fun member(owner: Ref, name: String, write: Boolean = false, privateLibrary: Ref = owner.library): Node? {
        if (!write)
            lookup(owner.member("methods", name, privateLibrary))?.let {
                return it
            }
        return lookup(owner.member(if (write) "setters" else "getters", name, privateLibrary))
    }

    fun top(lib: Ref, name: String, write: Boolean = false): Node =
        member(lib, name, write)
            ?: exported(lib, name) { it.kind in listOf(Procedure, Field) && it.fits(write) }
            ?: error("No ${if(write)"setter" else "declaration"} $name in $lib")

    data class Selection(val receiver: Node, val target: Node) {
        val type
            get() = target.getterType.substitute(receiver.arguments)

        fun instantiate(types: List<Node>): Node = target.getterType.instantiate(types, receiver.arguments)
    }

    fun select(receiver: Node, name: String, privateLibrary: Ref, write: Boolean = false): Selection? {
        val visited = mutableSetOf<Ref>()
        fun search(type: Node): Selection? {
            val id = type.ref()
            if (!visited.add(id)) return null
            val c = resolve(id)
            val target = member(id, name, write, privateLibrary)
            if (target != null && !target.isStatic) return Selection(type, target)
            val parent = c.opt("supertype")
            if (parent != null)
                search(parent.substitute(type.arguments))?.let {
                    return it
                }
            for (s in c.nodes("interfaces")) search(s.substitute(type.arguments))?.let {
                return it
            }
            return null
        }
        return search(if (receiver.isInterface) receiver else objectType)
    }

    fun extensionTarget(owner: Node, name: String, kinds: Set<Int>): Node {
        val visited = mutableSetOf<Ref>()
        fun search(c: Node): Node? {
            if (!visited.add(c.ref())) return null
            for (d in c.nodes("descriptors")) {
                if (d.name == name && d.int("kind") in kinds) return resolve(d.ref("target"))
            }
            for (t in c.nodes("interfaces")) if (t.kind == ExtensionType)
                search(resolve(t.ref()))?.let {
                    return it
                }
            return null
        }
        return search(owner) ?: error("No extension member ${owner.ref()}.$name")
    }
}
