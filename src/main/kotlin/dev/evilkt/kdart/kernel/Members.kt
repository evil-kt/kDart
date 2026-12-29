package dev.evilkt.kdart.kernel

import dev.evilkt.kdart.kernel.Kind.*

private fun staticValue(target: Node): Value {
    val type = target.getterType
    if (target.kind == Field && target.flag(Storage.CONST)) {
        val constant = target.child("initializer").child("constant")
        return Value(constantExpr(constant, type, -1), type)
    }
    if (target.kind == Procedure && !target.isGetter) {
        return Value(constantExpr(node(StaticTearOffConstant, "target" to target.ref()), type, -1), type)
    }
    return Value(node(StaticGet, "target" to target.accessRef()), type)
}

internal fun Body.top(lib: Ref, name: String) = staticValue(scope.top(lib, name))

internal fun Body.look(type: Node, name: String, write: Boolean = false): KernelScope.Selection =
    scope.select(type, name, lib, write) ?: error("No ${if(write)"setter" else "member"} $name on $type")

internal fun Body.get(receiver: Value, name: String): Value {
    val binding = look(receiver.type, name)
    val m = binding.target
    val type = binding.type
    val op = if (m.kind == Procedure && !m.isGetter) InstanceTearOff else InstanceGet
    return Value(
        node(
            op,
            "receiver" to receiver.e,
            "name" to m["name"],
            "type" to type,
            "target" to m.accessRef(),
            "origin" to m.origin),
        type)
}

internal fun Body.put(receiver: Value, name: String, value: Value): Value {
    val m = look(receiver.type, name, true).target
    return Value(
        node(
            InstanceSet,
            "receiver" to receiver.e,
            "name" to m["name"],
            "value" to value.e,
            "target" to m.accessRef(true),
            "origin" to m.origin),
        value.type)
}

internal fun applyFunction(fn: Value, args: Node): Value {
    require(fn.type.isFunction) { "Not callable: ${fn.type}" }
    return Value(
        node(FunctionInvocation, "access" to 1, "receiver" to fn.e, "args" to args, "functionType" to fn.type),
        fn.type.result)
}

private fun staticType(e: Node): Node? =
    when (e.kind) {
        PositiveIntLiteral,
        NegativeIntLiteral,
        BigIntLiteral -> intType
        DoubleLiteral -> doubleType
        VariableGet -> e.opt("promoted") ?: e.child("variable").type
        Let -> staticType(e.child("body"))
        BlockExpression -> staticType(e.child("value"))
        FunctionInvocation -> e.child("functionType").opt("result")
        else -> e.opt("type")
    }

private val arithmetic = setOf("+", "-", "*", "%", "remainder")
private val numbers = setOf(intType.ref(), doubleType.ref(), numType.ref())

internal fun Body.method(receiver: Value, name: String, args: Node): Value {
    if (name == "call" && receiver.type.isFunction) return applyFunction(receiver, args)
    val binding = look(receiver.type, name)
    val m = binding.target
    if (m.kind == Field || m.isGetter) return applyFunction(get(receiver, name), args)
    val ft = binding.instantiate(args.arguments)
    val source = receiver.type["ref"]
    val type =
        when {
            source in numbers && name in arithmetic && args.positional.size == 1 -> {
                val second = staticType(args.positional.single())?.get("ref")
                when {
                    source == doubleType.ref() || second == doubleType.ref() -> doubleType
                    source == intType.ref() && second == intType.ref() -> intType
                    else -> numType
                }
            }
            source in numbers && name == "clamp" && args.positional.all { staticType(it)?.get("ref") == source } ->
                receiver.type
            else -> ft.result
        }
    return Value(
        node(
            InstanceInvocation,
            "receiver" to receiver.e,
            "name" to m["name"],
            "args" to args,
            "functionType" to ft,
            "type" to type,
            "target" to m.ref(),
            "origin" to m.origin),
        type)
}

internal fun Body.construct(cls: Node, key: String, args: Node): Value {
    if (args.arguments.isEmpty() && cls.parameters.isNotEmpty()) args["types"] = List(cls.parameters.size) { dynamicType }
    val t = interfaceType(cls.ref(), args.arguments)
    var target =
        scope.lookup(cls.ref().member("constructors", key))
            ?: scope.lookup(cls.ref().member("factories", key))
            ?: error("Missing constructor ${cls.ref()}.$key")
    val visited = mutableSetOf<Ref>()
    while (target.isFactory) {
        val redirect = target.function.opt("redirect") ?: break
        require(visited.add(target.ref())) { "Constructor cycle in $target" }
        if (redirect["error"] != null) error(redirect.string("error"))
        // Kernel numbers a factory's own binders after the enclosing
        // class binders, even though a static factory cannot capture them.
        val binders = List(w.memberOwner(target)!!.parameters.size) { dynamicType } + args.arguments
        args["types"] = redirect.arguments.map { it.substitute(binders) }
        target = scope.resolve(redirect.ref("target"))
    }
    return Value(
        node(
            if (target.kind == Constructor) ConstructorInvocation else StaticInvocation,
            "target" to target.ref(),
            "args" to args),
        t)
}

internal fun Body.invoke(target: Node, args: Node): Value {
    require(target.kind == Procedure) { "Not a procedure $target" }
    val fn = target.function
    if (args.arguments.isEmpty() && fn.parameters.isNotEmpty()) args["types"] = List(fn.parameters.size) { dynamicType }
    val outer = w.memberOwner(target)?.parameters.orEmpty()
    val ft = fn.signature().instantiate(args.arguments, List(outer.size) { dynamicType })
    return Value(node(StaticInvocation, "target" to target.ref(), "args" to args), ft.result)
}

internal fun Body.classMember(c: Node, key: String, args: Node?): Value {
    val target = scope.member(c.ref(), key)?.takeIf { it.isStatic }
    if (args != null) {
        if (target?.kind == Procedure) return invoke(target, args)
        return construct(c, key, args)
    }
    return staticValue(target ?: error("Missing static member ${c.ref()}.$key"))
}

internal fun Body.callSuper(x: Json): Value {
    member.addFlag(Method.SUPER)
    val binding = look(requireNotNull(cls).child("supertype"), x.name)
    val target = binding.target
    val expression =
        node(
            if (x.op == "read") SuperPropertyGet else SuperMethodInvocation,
            "receiver" to self().e,
            "name" to target["name"],
            "target" to target.accessRef(),
            "origin" to target.origin)
    if (x.op == "read") return Value(expression, binding.type)
    val arguments = args(x.list("args"), x.list("types").map(w::type))
    expression["args"] = arguments
    return Value(expression, binding.instantiate(arguments.arguments).result)
}

internal fun Body.readName(x: Json): Value {
    val key = x.name
    if (!x.has("unit")) {
        locals[key]?.let {
            return local(it)
        }
        if (cls != null) {
            if (!member.isStatic && scope.select(self().type, key, lib) != null) return get(self(), key)
            if (scope.member(cls.ref(), key)?.isStatic == true) return classMember(cls, key, null)
        }
    }
    return top(owner(x), key)
}

internal fun Body.assign(lhs: Json, next: Value): Value {
    val target = lhs.opt("receiver")
    if (target != null) {
        val a = value(target)
        if (lhs.op == "index") return method(a, "[]=", values(value(lhs.child("index")), next))
        if (a.type.kind == ExtensionType) return extensionMember(a, lhs.name, 5, listOf(next))
        return put(a, lhs.name, next)
    }
    if (!lhs.has("unit")) {
        locals[lhs.name]?.let {
            return Value(node(VariableSet, "variable" to it, "value" to next.e), next.type)
        }
        if (cls != null) {
            val slot = w.backed[cls.ref()]?.get(lhs.name) ?: lhs.name
            if (scope.select(self().type, slot, lib, true) != null) return put(self(), slot, next)
        }
    }
    val m = scope.top(owner(lhs), lhs.name, true)
    return Value(node(StaticSet, "target" to m.accessRef(true), "value" to next.e), next.type)
}

/**
 * Bind the receiver once, outside both closures. Using Let here would give dart2js an expression lifetime instead of a
 * captured lexical value.
 */
internal fun Body.reference(x: Json): Value {
    val t = w.type(x.type)
    val start = x.at
    fun parameter(name: String, type: Node) =
        node(PositionalParameter, "name" to name, "type" to type, "flags" to Param.FINAL, "at" to start)
    fun callback(pos: List<Node>, returnType: Node, stmt: Node): Value {
        val fn = function(pos, emptyList(), pos.size, returnType, false, start, x.number("end") - 1)
        fn["body"] = stmt
        return closure(fn).at(start)
    }
    val receiver = x.opt("receiver")?.let(::value)
    val bound = receiver?.let { parameter("receiver", it.type) }
    val target = if (bound == null) readName(x) else get(local(bound), x.name)
    val callbacks = mutableListOf(callback(emptyList(), t, returnValue(target.e, start)).e)
    if (x.flag("write")) {
        val arg = parameter("next", t)
        val update = if (bound == null) assign(x, local(arg)) else put(local(bound), x.name, local(arg))
        callbacks.add(callback(listOf(arg), voidType, statement(update.e)).e)
    }
    val name = if (x.flag("write")) "KMutableProperty0" else "KProperty0"
    val result = construct(w.classifier(w.library("kdart_properties"), name), "", arguments(callbacks, types = listOf(t)))
    if (bound == null) return result
    return applyFunction(callback(listOf(bound), result.type, returnValue(result.e, start)), values(receiver))
}

internal fun Body.imported(x: Json): Value {
    val key = x.text("library")
    val fn = w.program.bindings.getValue(key).getValue(x.name)
    val lib = w.library(key)
    val target = fn.text("target", fn.name)
    val params = fn.list("parameters")
    val inputs = x.list("args")
    val pos = mutableListOf<Value>()
    val named = linkedMapOf<String, Node>()
    for ((i, input) in inputs.withIndex()) {
        val next = value(input.child("value"))
        if (fn.text("kind") == "list") {
            pos.add(next)
            continue
        }
        val p = if (input.has("key")) params.single { it.name == input.text("key") } else params[i]
        if (p.flag("named")) named[p.name] = next.e
        else {
            check(p == params[i]) { "Reordered positional argument ${p.name}" }
            pos.add(next)
        }
    }
    w.calls.add(
        mapOf(
            "from" to d.file.name, "to" to (w.program.binary.uris[key] ?: "$key.dart"), "name" to target, "offset" to x.at))
    val args = arguments(pos.map { it.e }, named, x.list("types").map(w::type))
    val name = target.substringBefore('.')
    return when {
        fn.text("kind") == "list" -> listValue(interfaceType(w.classifier(lib, target).ref()), pos)
        fn.text("kind") == "constructor" -> construct(w.classifier(lib, name), target.substringAfter('.', ""), args)
        '.' !in target -> invoke(scope.top(lib, target), args)
        else ->
            classMember(
                w.classifier(lib, name), target.substringAfter('.'), args.takeUnless { fn.text("kind") == "constant" })
    }
}

internal fun Body.native(x: Json): Value {
    val symbol = x.child("target")
    val lib = w.resolve(symbol)
    val path = symbol.name.split('.')
    val name = path.first()
    val args = if (x.flag("get")) null else args(x.list("args"), x.list("types").map(w::type))
    if (args == null && symbol.text("library") == "package:web/web.dart" && path.size == 1)
        return jsCall("getProperty", scope.top(lib, name).getterType, listOf(global(), text(name)))
    if (symbol.text("library") == "dart:math" && name in setOf("min", "max") && args != null && args.arguments.isEmpty())
        args["types"] = listOf(w.type(x.child("hint")))
    if (name == "Future" && path.size == 2 && args != null && args.arguments.isEmpty()) args["types"] = listOf(voidType)
    val cls = scope.classifier(lib, name)
    if (path.size == 1) {
        if (args == null) return top(lib, name)
        if (cls != null && cls.kind == Class) return construct(cls, "", args)
        return invoke(scope.top(lib, name), args)
    }
    if (cls != null && path.size == 2) return classMember(cls, path.last(), args)
    var bound = if (cls == null) top(lib, name) else classMember(cls, path[1], null)
    val start = if (cls == null) 1 else 2
    for (i in start until path.lastIndex) bound = get(bound, path[i])
    return if (args == null) get(bound, path.last()) else method(bound, path.last(), args)
}

internal fun awaited(v: Value): Value {
    val result = if (v.type["ref"] == async.child("Future")) v.type.arguments.single() else v.type
    return Value(node(AwaitExpression, "operand" to v.e), result)
}
