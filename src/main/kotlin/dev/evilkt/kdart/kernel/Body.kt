package dev.evilkt.kdart.kernel

import dev.evilkt.kdart.kernel.Kind.*

internal data class Value(val e: Node, val type: Node) {
    fun at(position: Int): Value {
        e.at(position)
        return this
    }

    fun nonNull() = Value(e, type.nonNull())
}

internal fun values(vararg values: Value, types: List<Node> = emptyList()) = arguments(values.map { it.e }, types = types)

internal fun nothing() = Value(Node(NullLiteral), nullType)

internal fun integer(number: Long) = Value(intLiteral(number), intType)

internal fun text(value: String) = Value(node(StringLiteral, "value" to value), stringType)

internal fun listValue(type: Node, values: List<Value>) =
    Value(node(ListLiteral, "expressions" to values.map { it.e }, "type" to type), builtin("List", type))

internal fun blockValue(statements: List<Node>, result: Value) =
    Value(node(BlockExpression, "statements" to statements, "value" to result.e), result.type)

internal class Body(val w: World, val d: Declaration, val member: Node) {
    val scope = w.scope
    val lib = member.ref().library
    val cls = w.memberOwner(member)
    var at = d.offset
    var locals = mutableMapOf<String, Node>()
    val exits = mutableListOf<Node>()
    val continues = mutableListOf<Node>()
    val used = mutableSetOf<Node>()
    var localId = 1

    fun self() = Value(Node(ThisExpression), requireNotNull(cls).thisType()).at(at)

    fun owner(x: Json) = if (x.has("unit")) w.library(x.text("unit")) else lib

    fun bind(fn: Node) {
        for (p in fn.vars) locals[p.name] = p
    }

    inline fun <T> nested(build: () -> T): T {
        val saved = locals
        locals = saved.toMutableMap()
        try {
            return build()
        } finally {
            locals = saved
        }
    }

    fun args(inputs: List<Json>, types: List<Node> = emptyList()): Node {
        val pos = mutableListOf<Node>()
        val named = linkedMapOf<String, Node>()
        for (arg in inputs) {
            val next = value(arg.child("value"))
            if (arg.has("key")) require(named.put(arg.text("key"), next.e) == null) { "Duplicate named argument" }
            else pos.add(next.e)
        }
        return arguments(pos, named, types)
    }

    fun positional(x: Json) =
        x.list("args").map {
            require(!it.has("key")) { "Unexpected named argument ${it.text("key")}" }
            value(it.child("value"))
        }

    fun local(v: Node) = Value(variableGet(v, at), v.type)

    fun once(v: Value, body: (() -> Value) -> Value): Value {
        val offset = at
        val slot =
            node(
                SyntheticVariable,
                "at" to offset,
                "name" to "_bound",
                "type" to v.type,
                "flags" to (Param.FINAL or Param.DEFAULT),
                "initializer" to v.e)
        val result = body { local(slot).at(offset) }
        return Value(node(Let, "variable" to slot, "body" to result.e), result.type).at(offset)
    }

    fun closure(fn: Node) = Value(node(FunctionExpression, "function" to fn, "id" to localId++), fn.signature())

    fun lambda(x: Json, forceAsync: Boolean = false): Value {
        val fn = w.signature(if (forceAsync) x.deepCopy().apply { addProperty("async", true) } else x)
        fn["body"] = block(x.child("body"), fn)
        return closure(fn).at(x.at)
    }

    fun block(x: Json, fn: Node? = null): Node = nested {
        if (fn != null) bind(fn)
        node(Block, "statements" to x.list("lines").map(::statement), "at" to x.at, "end" to (x.number("end") - 1))
    }

    fun statement(x: Json): Node {
        at = x.at
        val result =
            when (x.op) {
                "block" -> block(x)
                "local" -> {
                    val initial = x.opt("value")?.let(::value)
                    val v =
                        node(
                            LocalVariable,
                            "name" to x.name,
                            "at" to x.at,
                            "type" to w.type(x.type),
                            "initializer" to initial?.e,
                            "flags" to
                                ((if (x.flag("mutable")) 0 else Param.FINAL) or if (initial == null) 0 else Param.DEFAULT))
                    locals[x.name] = v
                    declareLocal(v)
                }
                "return" -> node(ReturnStatement, "expression" to x.opt("value")?.let { value(it).e })
                "do" -> node(ExpressionStatement, "expression" to value(x.child("value")).e)
                "if" -> branch(value(x.child("test")).e, statement(x.child("yes")), x.opt("no")?.let(::statement))
                "while",
                "for" -> nested { loop(x) }
                "break",
                "continue" -> {
                    val label = (if (x.op == "break") exits else continues).last()
                    used.add(label)
                    node(BreakStatement, "label" to label)
                }
                "function" -> {
                    val fn = w.signature(x)
                    val v =
                        node(
                            LocalFunctionVariable,
                            "name" to x.name,
                            "type" to fn.signature(),
                            "at" to x.at,
                            "flags" to Param.FINAL)
                    locals[x.name] = v
                    fn["body"] = block(x.child("body"), fn)
                    node(FunctionDeclaration, "id" to localId++, "variable" to v, "function" to fn)
                }
                "try" -> tryStatement(x)
                "when" -> whenStatement(x)
                else -> error("Unsupported statement ${x.op}")
            }
        at = x.at
        return result.at(x.at)
    }

    fun value(x: Json): Value {
        at = x.at
        try {
            var res = expression(x)
            if (x.flag("suspend") && x.text("symbol") != "kdart.Future.await") res = awaited(res)
            val hint = x.opt("hint")
            // The corresponding Dart map views are Iterable, not Set.
            val view = x.op == "read" && x.name in mapViews && x.text("symbol").startsWith("kotlin.collections.")
            val refine =
                res.type.kind == DynamicType ||
                    res.type.kind == TypeParameterType ||
                    res.e.kind == VariableGet ||
                    x.op in narrowed
            if (hint != null &&
                refine &&
                !view &&
                x.op != "lambda" &&
                x.op != "reference" &&
                hint.name != "kotlin.Unit" &&
                hint.name != "kotlin.Nothing" &&
                "KFunction" !in hint.name) {
                val type = w.type(hint)
                if (res.e.kind == VariableGet && !res.type.isFunction && !res.type.sameType(type)) res.e["promoted"] = type
                res = Value(res.e, type)
            }
            at = x.at
            return res.at(x.at)
        } catch (e: Exception) {
            if (e is KernelExpressionException) throw e
            throw KernelExpressionException("${d.file.position(x.at)} ${x.op} ${x.name}: ${e.message}", e)
        }
    }

    private fun expression(x: Json): Value {
        val source = x.opt("receiver")
        if (source != null && x.op in accesses) {
            if (source.op == "super") return callSuper(x)
            if (source.op == "classRef") {
                val owner = scope.resolve(w.type(source.type).ref())
                return classMember(owner, x.name, if (x.op == "invoke") args(x.list("args"), x.list("types").map(w::type)) else null)
            }
            val target = value(source)
            return if (!x.flag("safe")) readMember(x, target)
            else once(target) { read -> choose(eqNull(read()), nothing(), readMember(x, read().nonNull())) }
        }
        return when (x.op) {
            "null" -> nothing()
            "bool" -> Value(Node(if (x.flag("value")) TrueLiteral else FalseLiteral), boolType)
            "int" -> integer(x.text("value").toLong())
            "double" ->
                Value(
                    node(
                        DoubleLiteral,
                        "value" to
                            if (x.text("value") == "infinity") Double.POSITIVE_INFINITY else x.get("value").asDouble),
                    doubleType)
            "string" -> text(x.text("value"))
            "list" -> collection(x)
            "concat" -> Value(node(StringConcatenation, "expressions" to x.list("pieces").map { value(it).e }), stringType)
            "read",
            "tearOff" -> readName(x)
            "choose" -> choose(value(x.child("test")).e, value(x.child("yes")), value(x.child("no")))
            "when" -> whenValue(x)
            "blockValue" -> nested { blockValue(x.list("lines").map(::statement), value(x.child("value"))) }
            "binary" -> binary(x)
            "pre",
            "post" -> {
                val v = x.child("value")
                when (val op = x.text("operator")) {
                    "++",
                    "--" -> modify(v, op.take(1), integer(1), x.op == "post")
                    "!!" -> {
                        val a = value(v)
                        Value(node(NullCheck, "operand" to a.e), a.type.nonNull())
                    }
                    "!" -> Value(node(Not, "operand" to value(v).e), boolType)
                    "-" -> method(value(v), "unary-", arguments())
                    "+" -> value(v)
                    else -> error("Unknown unary operator $op")
                }
            }
            "index" -> method(value(x.child("receiver")), "[]", values(value(x.child("index"))))
            "import" -> imported(x)
            "builtin" -> builtinCall(x)
            "new" -> {
                val t = w.type(x.type)
                val key = x.text("key")
                val args = args(x.list("args"), t.arguments)
                if (t.kind == ExtensionType) extensionConstructor(t, key, args)
                else construct(scope.resolve(t.ref()), key, args)
            }
            "native" -> native(x)
            "this" -> self()
            "method" -> {
                val fn = locals[x.name]
                val args = args(x.list("args"), x.list("types").map(w::type))
                if (fn != null) applyFunction(local(fn), args) else method(self(), x.name, args)
            }
            "static" -> {
                val p = scope.top(owner(x), x.name)
                invoke(p, args(x.list("args"), x.list("types").map(w::type)))
            }
            "is" -> {
                val test = node(IsExpression, "operand" to value(x.child("value")).e, "type" to w.type(x.type))
                Value(if (x.flag("negated")) node(Not, "operand" to test) else test, boolType)
            }
            "cast" -> {
                val v = value(x.child("value"))
                val type = w.type(x.type)
                if (x.flag("safe"))
                    once(v) { read ->
                        choose(node(IsExpression, "operand" to read().e, "type" to type), Value(read().e, type), nothing())
                    }
                else Value(node(AsExpression, "operand" to v.e, "type" to type), type)
            }
            "callback" -> applyFunction(readName(x), args(x.list("args")))
            "reference" -> reference(x)
            "lambda" -> lambda(x)
            "throw" -> Value(node(Throw, "expression" to value(x.child("value")).e), neverType)
            else -> error("No expression mapping for ${x.op}")
        }
    }

    companion object {
        private val narrowed = setOf("choose", "when", "binary", "blockValue", "cast")
        private val accesses = setOf("invoke", "read", "tearOff")
        private val mapViews = setOf("entries", "keys", "values")
    }
}

private class KernelExpressionException(message: String, cause: Throwable) : IllegalStateException(message, cause)
