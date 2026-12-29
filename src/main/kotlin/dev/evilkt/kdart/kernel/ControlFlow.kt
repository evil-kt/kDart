package dev.evilkt.kdart.kernel

import dev.evilkt.kdart.kernel.Kind.*

internal fun branch(test: Node, yes: Node, no: Node? = null) =
    node(IfStatement, "condition" to test, "then" to yes, "otherwise" to (no ?: Node(EmptyStatement)))

internal fun eqNull(v: Value) = node(EqualsNull, "expression" to v.e)

internal fun choose(test: Node, a: Value, b: Value): Value {
    val t =
        when {
            a.type.sameType(b.type) || b.type.kind == NeverType -> a.type
            a.type.kind == NeverType -> b.type
            a.type.kind == NullType -> b.type.nullable()
            b.type.kind == NullType || a.type.nullable().sameType(b.type.nullable()) -> a.type.nullable()
            else -> objectNullable
        }
    return Value(node(ConditionalExpression, "condition" to test, "then" to a.e, "otherwise" to b.e, "type" to t), t)
}

private fun Body.compare(a: Value, b: Value, op: String): Value {
    val test =
        when {
            op == "===" || op == "!==" -> invoke(scope.top(core, "identical"), values(a, b)).e
            a.type.kind == NullType -> eqNull(b)
            b.type.kind == NullType -> eqNull(a)
            else -> {
                val eq = look(a.type, "==")
                node(
                    EqualsCall,
                    "left" to a.e,
                    "right" to b.e,
                    "functionType" to eq.type,
                    "target" to eq.target.ref(),
                    "origin" to eq.target.origin)
            }
        }
    return Value(if (op.startsWith('!')) node(Not, "operand" to test) else test, boolType)
}

private fun declaration(v: Node) = node(VariableDeclaration, "at" to v.int("at", -1), "variable" to v)

internal fun declareLocal(v: Node) = node(VariableStatement, "at" to v.int("at", -1), "declaration" to declaration(v))

private fun Body.temp(name: String, value: Value, mutable: Boolean = false) =
    node(
        LocalVariable,
        "name" to name,
        "at" to at,
        "type" to value.type,
        "initializer" to value.e,
        "flags" to (Param.DEFAULT or if (mutable) 0 else Param.FINAL))

private fun Body.label(label: Node, body: Node): Node {
    if (!used.remove(label)) return body
    label["body"] = body
    return label
}

internal fun Body.loop(x: Json): Node {
    val exit = node(LabeledStatement, "at" to at)
    val next = node(LabeledStatement, "at" to at)
    exits.add(exit)
    continues.add(next)
    fun body() = label(next, statement(x.child("body")))
    val loop =
        if (x.op == "while") node(WhileStatement, "condition" to value(x.child("test")).e, "body" to body())
        else {
            val range = x.child("range")
            val name = x.text("param")
            if (range.op == "range") {
                val op = range.text("operator")
                val down = op == "downTo"
                val start = temp("_start", value(range.child("from")), true)
                val end = temp("_end", value(range.child("to")))
                val item = temp(name, local(start))
                locals[name] = item
                val check =
                    method(
                        local(start),
                        when {
                            down -> ">="
                            op == ".." -> "<="
                            else -> "<"
                        },
                        values(local(end)))
                val step = method(local(start), if (down) "-" else "+", values(integer(1)))
                node(
                    ForStatement,
                    "variables" to listOf(declaration(start), declaration(end)),
                    "condition" to check.e,
                    "updates" to listOf(node(VariableSet, "variable" to start, "value" to step.e)),
                    "body" to node(Block, "statements" to listOf(declareLocal(item), body())))
            } else iterate(name, value(range)) { body() }
        }
    exits.removeLast()
    continues.removeLast()
    return label(exit, loop)
}

private fun Body.iterate(name: String, range: Value, body: () -> Node): Node = nested {
    // Allocate a fresh final local for each iteration, including when a closure captures it.
    val iterator = temp("_iterator", get(range, "iterator"))
    val item = temp(name, get(local(iterator), "current"))
    locals[name] = item
    val loop =
        node(
            WhileStatement,
            "condition" to method(local(iterator), "moveNext", arguments()).e,
            "body" to node(Block, "statements" to listOf(declareLocal(item), body())))
    node(Block, "statements" to listOf(declareLocal(iterator), loop))
}

internal fun Body.collection(x: Json): Value {
    val entries = x.list("items")
    val type = w.type(x.child("element"))
    if (entries.none { it.op == "group" || it.op == "spread" }) return listValue(type, entries.map(::value))
    val v = temp("_children", listValue(type, emptyList()))
    val body = mutableListOf(declareLocal(v))
    for (entry in entries) {
        fun append(method: String, x: Json) = statement(method(local(v), method, values(value(x))).at(entry.at).e)
        body +=
            when (entry.op) {
                "group" ->
                    iterate(entry.text("param"), value(entry.child("range"))) { append("addAll", entry.child("value")) }
                "spread" -> append("addAll", entry.child("value"))
                else -> append("add", entry)
            }
    }
    return blockValue(body, local(v))
}

internal fun Body.tryStatement(x: Json): Node {
    var body = statement(x.child("body"))
    val handlers =
        x.list("catches").map { c ->
            nested {
                val type = w.type(c.type)
                val v =
                    node(
                        CatchVariable,
                        "name" to if (c.name == "_") "ignored" else c.name,
                        "at" to c.at,
                        "type" to type,
                        "flags" to Param.FINAL)
                locals[c.name] = v
                node(Catch, "at" to c.at, "guard" to type, "exception" to v, "body" to statement(c.child("body")))
            }
        }
    if (handlers.isNotEmpty()) body = node(TryCatch, "body" to body, "catches" to handlers, "at" to x.at)
    x.opt("finally")?.let { body = node(TryFinally, "body" to body, "finalizer" to statement(it)) }
    return body
}

// Kotlin String.plus accepts Any?, while Dart's String.+ accepts only another String.
private fun Body.arithmetic(left: Value, operator: String, right: Value): Value {
    if (operator == "+" &&
        (left.type["ref"] == stringType.ref() || left.type.kind == NullType) &&
        (left.type.nullability == NULLABLE || !right.type.sameType(stringType))) {
        return Value(node(StringConcatenation, "expressions" to listOf(left.e, right.e)), stringType)
    }
    return method(left, operator, values(right))
}

internal fun Body.modify(lhs: Json, op: String, delta: Value, post: Boolean = false): Value {
    fun change(current: Value, write: (Value) -> Value): Value {
        fun next(old: Value) = arithmetic(old, op, delta)
        if (!post) return write(next(current))
        return once(current) { read ->
            val update = write(next(read()))
            blockValue(listOf(statement(update.e)), read())
        }
    }
    val target = lhs.opt("receiver") ?: return change(value(lhs)) { assign(lhs, it) }
    return once(value(target)) { read ->
        if (lhs.op == "index")
            once(value(lhs.child("index"))) { index ->
                change(method(read(), "[]", values(index()))) { method(read(), "[]=", values(index(), it)) }
            }
        else change(get(read(), lhs.name)) { put(read(), lhs.name, it) }
    }
}

private val operators =
    mapOf("and" to "&", "or" to "|", "xor" to "^", "shl" to "<<", "shr" to ">>", "ushr" to ">>>", "%" to "remainder")

internal fun Body.binary(x: Json): Value {
    val op = x.text("operator")
    val left = x.child("left")
    val right = x.child("right")
    if (op == "=") return assign(left, value(right))
    if (op in setOf("+=", "-=", "*=", "/=", "%=")) {
        val key =
            when {
                op == "%=" -> "remainder"
                op == "/=" && left.opt("hint")?.name != "kotlin.Double" -> "~/"
                else -> op.take(1)
            }
        return modify(left, key, value(right))
    }
    val a = value(left)
    if (op == "?:")
        return once(a) { read ->
            if (right.op == "return") blockValue(listOf(branch(eqNull(read()), statement(right))), read().nonNull())
            else choose(eqNull(read()), value(right), read().nonNull())
        }
    val b = value(right)
    if (op == "listPlus" || op == "concatList") {
        val type = w.type(x.child("hint"))
        val cls = scope.resolve(core.child("List"))
        val copy = temp("_copy", construct(cls, "of", values(a, types = type.arguments)))
        val append = method(local(copy), if (op == "listPlus") "add" else "addAll", values(b))
        val result = construct(cls, "unmodifiable", values(local(copy), types = type.arguments))
        return blockValue(listOf(declareLocal(copy), statement(append.e)), result)
    }
    return when (op) {
        "==",
        "!=",
        "===",
        "!==" -> compare(a, b, op)
        "&&",
        "||" ->
            Value(node(LogicalExpression, "left" to a.e, "operator" to if (op == "&&") 0 else 1, "right" to b.e), boolType)
        else -> arithmetic(a, operators[op] ?: op, b)
    }
}

private fun Body.condition(x: Json, read: (() -> Value)?): Node =
    x.list("tests")
        .map { test ->
            val item = value(test)
            if (read == null) item.e else compare(read(), item, "==").e
        }
        .reduce { a, b -> node(LogicalExpression, "left" to a, "operator" to 1, "right" to b) }

internal fun Body.whenStatement(x: Json): Node {
    val subject = x.opt("subject")?.let { temp("_subject", value(it)) }
    val read = subject?.let { v -> { local(v) } }
    var next: Node? = null
    for (b in x.list("branches").asReversed()) {
        val body = statement(b.child("body"))
        next = if (b.flag("else")) body else branch(condition(b, read), body, next)
    }
    return node(Block, "statements" to listOfNotNull(subject?.let(::declareLocal), next))
}

internal fun Body.whenValue(x: Json): Value {
    fun branches(read: (() -> Value)?): Value {
        var result: Value? = null
        for (b in x.list("branches").asReversed()) {
            val body = value(b.child("body"))
            result =
                if (b.flag("else")) body
                else choose(condition(b, read), body, result ?: error("when expression needs else"))
        }
        return requireNotNull(result)
    }
    val subject = x.opt("subject") ?: return branches(null)
    return once(value(subject), ::branches)
}
