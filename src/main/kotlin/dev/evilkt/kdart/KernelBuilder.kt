package dev.evilkt.kdart

import org.jetbrains.kotlin.psi.KtElement

/**
 * Flutter lowering uses the same operations as ordinary Kotlin. Every synthetic call retains the Kotlin site which caused
 * it to be emitted.
 */
internal class KernelBuilder(val ir: KernelEmitter, val site: KtElement) {
    val widget = flutter("Widget")
    val widgets = listOfType(widget)
    val context = flutter("BuildContext")
    val unit = IrType("kotlin.Unit")
    val bool = IrType("kotlin.Boolean")
    val int = IrType("kotlin.Int")

    fun flutter(name: String, vararg args: IrType) = IrType("dart.kflutter.$name", args.toList())

    fun listOfType(t: IrType) = IrType("kotlin.collections.List", listOf(t))

    fun op(kind: String, vararg fields: Pair<String, Any?>) = ir.node(site, kind, *fields)

    fun read(name: String, receiver: IrNode? = null) = op("read", "name" to name, "receiver" to receiver)

    fun str(value: String) = op("string", "value" to value)

    fun int(value: Int) = op("int", "value" to value.toString())

    fun num(value: Double) = op("double", "value" to value)

    fun bool(value: Boolean) = op("bool", "value" to value)

    fun constant(name: String) = op("native", "target" to IrSymbol(name, "kflutter.dart"), "get" to true)

    fun arguments(pos: List<IrNode>, named: Map<String, IrNode?>): List<IrNode> =
        pos.map { op("arg", "value" to it) } +
            named.mapNotNull { (key, value) -> value?.let { op("arg", "key" to key, "value" to it) } }

    fun make(
        name: String,
        vararg values: IrNode,
        named: Map<String, IrNode?> = emptyMap(),
        types: List<IrType> = emptyList()
    ) =
        op(
            "native",
            "target" to IrSymbol(name, "kflutter.dart"),
            "args" to arguments(values.toList(), named),
            "types" to types)

    fun new(t: IrType, vararg values: IrNode) =
        op("new", "type" to t, "args" to arguments(values.toList(), emptyMap()), "key" to "")

    fun call(
        receiver: IrNode,
        name: String,
        vararg values: IrNode,
        named: Map<String, IrNode?> = emptyMap(),
        types: List<IrType> = emptyList()
    ) = op("invoke", "receiver" to receiver, "name" to name, "args" to arguments(values.toList(), named), "types" to types)

    fun run(call: IrNode) = op("do", "value" to call)

    fun set(left: IrNode, right: IrNode) = run(binary(left, "=", right))

    fun ret(value: IrNode) = op("return", "value" to value)

    fun block(lines: List<IrNode>) = op("block", "lines" to lines)

    fun branch(test: IrNode, yes: IrNode, no: IrNode? = null) = op("if", "test" to test, "yes" to yes, "no" to no)

    fun choose(test: IrNode, yes: IrNode, no: IrNode) = op("choose", "test" to test, "yes" to yes, "no" to no)

    fun binary(a: IrNode, op: String, b: IrNode) = op("binary", "operator" to op, "left" to a, "right" to b)

    fun list(t: IrType, items: List<IrNode>) = op("list", "element" to t, "items" to items)

    fun local(name: String, type: IrType, v: IrNode) =
        op("local", "name" to name, "type" to type, "mutable" to false, "value" to v)

    fun param(name: String, t: IrType) = op("param", "name" to name, "type" to t)

    fun closure(params: List<Pair<String, IrType>>, t: IrType, lines: List<IrNode>) =
        op("lambda", "params" to params.map { param(it.first, it.second) }, "type" to t, "body" to block(lines))

    fun thunk(result: IrType, value: IrNode, vararg params: Pair<String, IrType>) =
        closure(params.toList(), result, listOf(ret(value)))

    fun dynamic(value: IrNode) = make("KDynamic", named = mapOf("builder" to thunk(widget, value, "_ctx" to context)))

    fun auto(value: IrNode) = make("KAuto.node", thunk(widget, value))

    fun function(name: String, t: IrType, params: List<IrNode>, body: List<IrNode>) =
        op("function", "name" to name, "offset" to site.textOffset, "type" to t, "params" to params, "body" to block(body))

    fun getter(name: String, t: IrType, read: IrNode, write: IrNode? = null) =
        op(
            "property",
            "name" to name,
            "offset" to site.textOffset,
            "type" to t,
            "getter" to block(listOf(ret(read))),
            "setter" to write?.let { block(listOf(it)) })

    fun field(name: String, t: IrType) =
        op("property", "name" to name, "offset" to site.textOffset, "mutable" to true, "type" to t)

    fun klass(name: String, parent: IrType, params: List<IrNode>, members: List<IrNode>, init: List<IrNode> = emptyList()) =
        op(
            "class",
            "name" to name,
            "offset" to site.textOffset,
            "parent" to parent,
            "params" to params,
            "members" to members,
            "init" to init)
}
