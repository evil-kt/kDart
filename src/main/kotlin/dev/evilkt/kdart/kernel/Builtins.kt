package dev.evilkt.kdart.kernel

import dev.evilkt.kdart.kernel.Kind.*

private val mapped =
    mapOf(
        "lowercase" to "toLowerCase",
        "uppercase" to "toUpperCase",
        "toLong" to "toInt",
        "invoke" to "call",
        "trimStart" to "trimLeft",
        "trimEnd" to "trimRight",
        "coerceIn" to "clamp",
        "replace" to "replaceAll",
        "indexOfFirst" to "indexWhere",
        "indexOfLast" to "lastIndexWhere",
        "all" to "every",
        "toMutableList" to "toList",
        "joinToString" to "join",
        "subList" to "sublist")
private val properties = setOf("isEmpty", "isNotEmpty", "first", "last", "single")
private val iterableOps = setOf("take", "drop", "filter", "map")

internal fun Body.readMember(x: Json, receiver: Value): Value {
    interop(receiver, x)?.let {
        return it
    }
    val key = x.name
    if (x.op == "read" || x.op == "tearOff") {
        if (key == "name" && receiver.type.isInterface && scope.resolve(receiver.type.ref()).flag(2))
            return invoke(extension(core, "EnumName", "name"), values(receiver))
        if (key == "lastIndex") return method(get(receiver, "length"), "-", values(integer(1)))
        return get(receiver, key)
    }
    val types = x.list("types").map(w::type)
    val symbol = x.text("symbol")
    val entries = x.list("args")
    if (symbol.startsWith("dart.") && symbol.substringAfter('.').substringBefore('.') in w.program.binary.uris) {
        val function = look(receiver.type, key).target.function
        val parameters = function.vars
        val positional = mutableListOf<Node>()
        val named = linkedMapOf<String, Node>()
        for ((index, arg) in entries.withIndex()) {
            val parameter = if (arg.has("key")) parameters.single { it.name == arg.text("key") } else parameters[index]
            val expression = value(arg.child("value")).e
            if (parameter.kind == NamedParameter) named[parameter.name] = expression
            else {
                require(function.positional[positional.size] === parameter) {
                    "Reordered positional argument ${parameter.name}"
                }
                positional.add(expression)
            }
        }
        return method(receiver, key, arguments(positional, named, types))
    }
    when (symbol) {
        "kdart.Future.await" -> return awaited(receiver)
        "kdart.Future.ignore" ->
            return invoke(extension(async, "FutureExtensions", "ignore"), values(receiver, types = receiver.type.arguments))
        "kdart.Future.then",
        "kdart.Future.chain" -> {
            val result = types.ifEmpty { listOf(w.type(x.child("hint").list("args").first())) }
            return method(receiver, "then", args(entries, result))
        }
    }
    if (types.isNotEmpty() || entries.any { it.has("key") }) return method(receiver, key, args(entries, types))
    val values = positional(x)
    val inputs = arguments(values.map { it.e })
    if (symbol.startsWith("kotlin.")) {
        if (key in properties && values.isEmpty()) return get(receiver, key)
        if (key == "firstOrNull" || key == "lastOrNull") {
            val filtered = if (values.isEmpty()) receiver else method(receiver, "where", inputs)
            return once(filtered) { read ->
                choose(get(read(), "isEmpty").e, nothing(), get(read(), if (key == "firstOrNull") "first" else "last"))
            }
        }
        if (key in iterableOps) {
            val method =
                when (key) {
                    "drop" -> "skip"
                    "filter" -> "where"
                    else -> key
                }
            if (key == "map") inputs["types"] = listOf(w.type(x.child("hint").list("args").first()))
            val iterable = method(receiver, method, inputs)
            return method(iterable, "toList", arguments(named = mapOf("growable" to Node(FalseLiteral))))
        }
        if (key == "any" && values.isEmpty()) return get(receiver, "isNotEmpty")
        if (key == "count") return get(if (values.isEmpty()) receiver else method(receiver, "where", inputs), "length")
        if (key == "isBlank" || key == "isNotBlank")
            return get(method(receiver, "trim", arguments()), if (key == "isBlank") "isEmpty" else "isNotEmpty")
        if (symbol.endsWith(".invoke") && key != "invoke") return applyFunction(get(receiver, key), inputs)
        mapped[key]?.let {
            return method(receiver, it, inputs)
        }
    }
    return method(receiver, key, inputs)
}

internal fun Body.builtinCall(x: Json): Value {
    val symbol = x.text("symbol")
    val entries = x.list("args")
    when (symbol) {
        "kdart.future",
        "kdart.launch" -> {
            val task = applyFunction(lambda(entries.single().child("value"), true), arguments())
            return if (symbol == "kdart.future") task else invoke(scope.top(async, "unawaited"), values(task))
        }
        "kotlin.collections.mutableMapOf",
        "kotlin.collections.emptyMap",
        "kotlin.collections.mapOf",
        "kotlin.collections.linkedMapOf" -> {
            val t = w.type(x.type)
            val items = entries.map { arg ->
                val pair = arg.child("value")
                require(pair.text("operator") == "to") { "Expected key to value pair" }
                node(MapEntry, "key" to value(pair.child("left")).e, "value" to value(pair.child("right")).e)
            }
            return Value(
                node(MapLiteral, "keyType" to t.arguments[0], "valueType" to t.arguments[1], "entries" to items), t)
        }
    }
    val vs = positional(x)
    val args = arguments(vs.map { it.e })
    return when (symbol) {
        "kdart.completedVoid",
        "kdart.completed" -> {
            args["types"] = w.type(x.child("hint")).arguments
            construct(scope.resolve(async.child("Future")), "value", args)
        }
        "kdart.identical" -> invoke(scope.top(core, "identical"), args)
        "kdart.rethrowError" -> Value(Node(Rethrow), neverType)
        "kotlin.collections.setOf",
        "kotlin.collections.mutableSetOf",
        "kotlin.collections.emptySet" -> {
            val t = w.type(x.type)
            val c = scope.resolve(t.ref())
            if (vs.isEmpty()) construct(c, "", arguments(types = t.arguments))
            else construct(c, "of", values(listValue(t.arguments.first(), vs), types = t.arguments))
        }
        "kotlin.io.println" -> invoke(scope.top(core, "print"), if (vs.isEmpty()) values(text("")) else args)
        "kotlin.io.print" -> error("print without newline")
        "kotlin.collections.listOf",
        "kotlin.collections.emptyList",
        "kotlin.collections.mutableListOf" -> listValue(w.type(x.type.list("args").first()), vs)
        else -> error("No Kernel mapping for $symbol")
    }
}
