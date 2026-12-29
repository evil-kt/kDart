package dev.evilkt.kdart.kernel

import dev.evilkt.kdart.kernel.Kind.*

/**
 * Materialize an anonymous mixin application from the actual SDK declaration. Member identity moves to the new class.
 * Private names still use the defining library and calls on 'this' may continue to target the mixin interface.
 */
internal fun World.mixin(owner: Declaration, parent: Node, mixin: Node): Node {
    val library = owner(owner)
    val source = scope.resolve(mixin.ref())
    val name = "_${owner.name}&${parent.ref().name}&${source.name}"
    val id = library.ref().child(name)
    val cls =
        owner.site(
            node(Class, "ref" to id, "name" to name, "flags" to 13, "supertype" to parent, "interfaces" to listOf(mixin)))
    add(library, cls)
    val ty = interfaceType(id)
    val fn = function(emptyList(), emptyList(), 0, ty, false, owner.offset, owner.end)
    fn["body"] = Node(EmptyStatement)
    add(
        cls,
        owner.site(
            node(
                Constructor,
                "ref" to id.member("constructors", ""),
                "flags" to 4,
                "name" to DartName(""),
                "function" to fn,
                "initializers" to
                    listOf(
                        node(
                            SuperInitializer,
                            "target" to parent.ref().member("constructors", ""),
                            "args" to arguments())))))

    fun move(ref: Ref): Ref =
        when {
            ref == mixin.ref() -> id
            ref.parent == null -> error("Unexpected mixin member $ref")
            else -> move(ref.parent).child(ref.name)
        }
    val copied = mutableMapOf<Node, Node>()
    fun clone(n: Node): Node {
        if (n.kind.constant) return n
        if (n.kind == TypeParameterType) return n.substitute(mixin.arguments)
        copied[n]?.let {
            return it
        }
        val result = Node(n.kind)
        copied[n] = result
        for (field in n.kind.fields) {
            val value = n.data[field.index] ?: continue
            val part =
                when (value) {
                    is Node -> clone(value)
                    is List<*> -> value.map { if (it is Node) clone(it) else it }
                    else -> value
                }
            result.data[field.index] = part
        }
        if (n.kind in setOf(SuperMethodInvocation, SuperPropertyGet, SuperPropertySet)) {
            val method = n["name"] as DartName
            val target =
                scope
                    .select(parent, method.text, method.library ?: source.ref().library, n.kind == SuperPropertySet)
                    ?.target ?: error("Cannot bind super.${method.text} in $name")
            result["target"] = target.accessRef(n.kind == SuperPropertySet)
            result["origin"] = target.origin
        }
        return result
    }
    for (member in source.nodes("fields") + source.nodes("procedures")) {
        if (member.isStatic || member.kind == Procedure && member.flag(Method.ABSTRACT)) continue
        val result = clone(member)
        for (key in listOf("ref", "getter", "setter")) (member[key] as? Ref)?.let { result[key] = move(it) }
        add(cls, result)
    }
    return ty
}
