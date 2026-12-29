package dev.evilkt.kdart.kernel

import dev.evilkt.kdart.kernel.Kind.*

internal fun Body.extension(lib: Ref, ext: String, name: String): Node {
    val declaration =
        scope.library(lib).nodes("extensions").singleOrNull { it.name == ext } ?: error("Missing extension $lib::$ext")
    val descriptor =
        declaration.nodes("descriptors").singleOrNull { it.name == name } ?: error("Missing extension member $ext.$name")
    return scope.resolve(descriptor.ref("target"))
}

internal fun Body.global() = top(Ref("dart:_js_helper"), "staticInteropGlobalContext")

/**
 * dart2js has transformed JS interop before the host is serialized. Bind to the same helpers in the target SDK, including
 * reified result types.
 */
internal fun Body.jsCall(name: String, result: Node, params: List<Value>): Value {
    val fn = scope.top(Ref("dart:js_util"), name)
    val args = arguments(params.map { it.e }, types = listOf(result))
    return Value(node(StaticInvocation, "target" to fn.ref(), "args" to args), result)
}

internal fun Body.externalJs(name: String, result: Node, values: List<Value>): Value {
    val parts = name.split('.')
    var receiver = global()
    for (part in parts.dropLast(1)) receiver = jsCall("_getPropertyTrustType", objectType, listOf(receiver, text(part)))
    return jsCall("_callMethodUnchecked${values.size}", result, listOf(receiver, text(parts.last())) + values)
}

internal fun Body.extensionMember(receiver: Value, name: String, kind: Int, rest: List<Value>): Value {
    val type = receiver.type
    val target = scope.extensionTarget(scope.resolve(type.ref()), name, setOf(kind))
    if (target.flag(Method.EXTERNAL) && target.ref().library.name.startsWith("package:web/")) {
        if (kind == 5)
            return jsCall("_setPropertyUnchecked", rest.single().type, listOf(receiver, text(name), rest.single()))
        val fn = if (kind == 4) "getProperty" else "_callMethodUnchecked${rest.size}"
        return jsCall(fn, target.function.result, listOf(receiver, text(name)) + rest)
    }
    return invoke(target, arguments((listOf(receiver) + rest).map { it.e }, types = type.arguments))
}

internal fun Body.extensionConstructor(type: Node, name: String, args: Node): Value {
    val target = scope.extensionTarget(scope.resolve(type.ref()), name, setOf(0, 1))
    if (target.flag(Method.EXTERNAL) && args.named.isEmpty() && target.ref().library.name.startsWith("package:web/")) {
        val ctor = jsCall("_getPropertyTrustType", objectType, listOf(global(), text(type.ref().name)))
        val helper = scope.top(Ref("dart:js_util"), "_callConstructorUnchecked${args.positional.size}")
        return Value(
            node(
                StaticInvocation,
                "target" to helper.ref(),
                "args" to arguments(listOf(ctor.e) + args.positional, types = listOf(type))),
            type)
    }
    return invoke(target, args)
}

internal fun Body.interop(receiver: Value, x: Json): Value? {
    val type = receiver.type
    val symbol = x.text("symbol", if (type.kind == ExtensionType) "kdart.js.${type.ref().name}.${x.name}" else "")
    val ext =
        when (symbol.replace("dart.js_interop.", "kdart.js.")) {
            "kdart.js.jsify" -> "NullableObjectUtilExtension"
            "kdart.js.toJS" -> "StringToJSString"
            "kdart.js.JSString.toDart" -> "JSStringToString"
            "kdart.js.JSPromise.toDart" -> "JSPromiseToFuture"
            "kdart.js.JSUint8Array.toDart" -> "JSUint8ArrayToUint8List"
            "kdart.js.toDart" -> when (type.ref().name) {
                "JSString" -> "JSStringToString"
                "JSPromise" -> "JSPromiseToFuture"
                "JSUint8Array" -> "JSUint8ArrayToUint8List"
                else -> null
            }
            else -> if (x.name == "toJS" && type.sameType(stringType)) "StringToJSString" else null
        }
    if (ext != null) {
        val target = extension(Ref("dart:js_interop"), ext, x.name)
        // The extension declaration decides its arity. An extension on Object?
        // (e.g. jsify) does not inherit the type arguments of a Map receiver.
        val types = if (target.function.parameters.isEmpty()) emptyList() else type.arguments
        return invoke(target, values(receiver, types = types))
    }
    return if (type.kind == ExtensionType) extensionMember(receiver, x.name, if (x.op == "read") 4 else 3, positional(x))
    else null
}
