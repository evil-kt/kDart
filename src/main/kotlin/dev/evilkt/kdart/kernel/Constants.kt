package dev.evilkt.kdart.kernel

import dev.evilkt.kdart.kernel.Kind.*

internal fun constantExpr(value: Node, type: Node, at: Int) =
    node(ConstantExpression, "at" to at, "type" to type, "constant" to value)

private fun integer(e: Json): Long =
    when (e.op) {
        "int" -> e.text("value").toLong()
        "pre" -> {
            require(e.text("operator") == "-")
            -integer(e.child("value"))
        }
        "binary" -> {
            val left = integer(e.child("left"))
            val right = integer(e.child("right"))
            when (val op = e.text("operator")) {
                "+" -> left + right
                "-" -> left - right
                "*" -> left * right
                "~/" -> left / right
                "%" -> left % right
                "shl" -> left shl right.toInt()
                "shr" -> left shr right.toInt()
                else -> error("Unsupported constant operator $op")
            }
        }
        else -> error("Expected integer constant, got ${e.op}")
    }

/**
 * Read constant initializers from the selected platform. In particular, follow redirecting const constructors rather than
 * hardcoding SDK fields.
 */
private class ConstConstructor(private val scope: KernelScope) {
    private val fields = linkedMapOf<Ref, Node>()
    private val stack = mutableSetOf<Ref>()

    private fun number(value: Node): Number {
        // dart2js normalizes numeric defaults (even those typed int) to doubles.
        if (value.kind == DoubleConstant) return value["value"] as Double
        require(value.kind == IntConstant) { "Expected a numeric Kernel constant" }
        val child = value.child("value")
        return when (child.kind) {
            NegativeIntLiteral -> -child.int("value").toLong()
            PositiveIntLiteral -> child.int("value").toLong()
            BigIntLiteral -> child.string("value").toLong()
            else -> error("Invalid integer ${child.kind}")
        }
    }

    private fun eval(e: Node, vars: Map<Node, Node>): Node =
        when (e.kind) {
            ConstantExpression,
            FileUriConstantExpression -> e.child("constant")
            VariableGet -> vars.getValue(e.child("variable"))
            StaticGet -> eval(scope.resolve(e.ref("target")).child("initializer"), emptyMap())
            PositiveIntLiteral,
            NegativeIntLiteral,
            BigIntLiteral -> node(IntConstant, "value" to e.copy("at" to -1))
            DoubleLiteral -> node(DoubleConstant, "value" to e["value"])
            NullLiteral -> Node(NullConstant)
            TrueLiteral,
            FalseLiteral -> node(BoolConstant, "value" to if (e.kind == TrueLiteral) 1 else 0)
            StringLiteral -> node(StringConstant, "value" to e["value"])
            InstanceInvocation -> {
                val left = number(eval(e.child("receiver"), vars))
                val right = number(eval(e.child("args").positional.single(), vars))
                if (left is Long && right is Long && e.name != "/") {
                    val result =
                        when (e.name) {
                            "+" -> left + right
                            "-" -> left - right
                            "*" -> left * right
                            "~/" -> left / right
                            else -> error("Unsupported const operator ${e.name}")
                        }
                    node(IntConstant, "value" to intLiteral(result))
                } else {
                    val a = left.toDouble()
                    val b = right.toDouble()
                    val result =
                        when (e.name) {
                            "+" -> a + b
                            "-" -> a - b
                            "*" -> a * b
                            "/" -> a / b
                            else -> error("Unsupported const operator ${e.name}")
                        }
                    node(DoubleConstant, "value" to result)
                }
            }
            else -> error("Unsupported SDK const expression ${e.kind}")
        }

    fun initialize(target: Ref, arguments: Node): List<Node> {
        if (target == core.child("Object").member("constructors", "")) return emptyList()
        require(stack.add(target)) { "Redirect cycle in const constructor $target" }
        val ctor = scope.resolve(target)
        require(ctor.kind == Constructor && ctor.flag(1)) { "Not a const constructor: $target" }
        val fn = ctor.function
        require(arguments.positional.size in fn.int("required")..fn.positional.size) { "Bad const arguments to $target" }
        val named = arguments.named.associate { it.name to it.child("value") }.toMutableMap()
        val params =
            fn.vars
                .mapIndexed { i, p ->
                    val value = if (i < fn.positional.size) arguments.positional.getOrNull(i) else named.remove(p.name)
                    p to (value ?: eval(p.child("initializer"), emptyMap()))
                }
                .toMap()
        require(named.isEmpty()) { "Unexpected const arguments ${named.keys}" }
        for (init in ctor.nodes("initializers")) {
            when (init.kind) {
                FieldInitializer -> fields[init.ref("target")] = eval(init.child("value"), params)
                SuperInitializer,
                RedirectingInitializer -> {
                    val args = init.child("args")
                    initialize(
                        init.ref("target"),
                        arguments(
                            args.positional.map { eval(it, params) },
                            args.named.associate { it.name to eval(it.child("value"), params) }))
                }
                else -> error("Unsupported SDK const initializer ${init.kind}")
            }
        }
        stack.remove(target)
        return fields.map { (key, value) -> node(ConstField, "field" to key, "value" to value) }
    }
}

/** Defaults and constants are part of the exported signature. */
internal fun World.constant(e: Json, at: Int): Node {
    val (value, t) =
        when (e.op) {
            "null" -> Node(NullConstant) to nullType
            "bool" -> node(BoolConstant, "value" to if (e.flag("value")) 1 else 0) to boolType
            "double" -> node(DoubleConstant, "value" to e.get("value").asDouble) to doubleType
            "string" -> node(StringConstant, "value" to e.text("value")) to stringType
            "int",
            "binary",
            "pre" -> node(IntConstant, "value" to intLiteral(integer(e))) to intType
            "builtin" -> {
                require(e.text("symbol") == "kotlin.collections.emptyList") { "Unsupported constant ${e.text("symbol")}" }
                val list = type(e.type)
                node(ListConstant, "type" to list.arguments.single()) to list
            }
            "new" -> {
                val ty = type(e.type)
                val klass = ty.ref()
                val fields =
                    if (klass.library in host.libraries) {
                        val (named, positionals) = e.list("args").partition { it.has("key") }
                        fun value(a: Json) = constant(a.child("value"), at).child("constant")
                        val arguments = arguments(positionals.map(::value), named.associate { it.text("key") to value(it) })
                        ConstConstructor(scope).initialize(klass.member("constructors", e.text("key")), arguments)
                    } else {
                        val d = classes.entries.singleOrNull { it.value.ref() == klass }?.key
                        require(d != null && d.header.flag("const") && d.header.opt("parent") == null) {
                            "Unsupported const constructor $klass"
                        }
                        val args = e.list("args")
                        d.params.mapIndexed { i, p ->
                            require(p.flag("field")) { "Expected a const field parameter ${p.name}" }
                            val arg =
                                if (p.flag("named")) args.singleOrNull { it.text("key") == p.name } else args.getOrNull(i)
                            val fieldValue = constant(arg?.child("value") ?: p.child("default"), at)
                            node(
                                ConstField,
                                "field" to klass.member("fields", p.name),
                                "value" to fieldValue.child("constant"))
                        }
                    }
                node(InstanceConstant, "ref" to klass, "types" to ty.arguments, "fields" to fields) to ty
            }
            else -> error("Unsupported constant ${e.op}")
        }
    return constantExpr(value, t, at)
}
