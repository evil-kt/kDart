package dev.evilkt.kdart

import dev.evilkt.kmr.type.*
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.*

/** Lower once, preserving evaluation order. Member lookup on Dart receivers is done against the target component. */
internal class KernelExpressions(private val ir: KernelEmitter) {
    private fun node(site: KtElement, op: String, vararg fields: Pair<String, Any?>) = ir.node(site, op, *fields)

    private fun fail(site: KtElement, reason: String): Nothing = ir.fail(site, reason)

    fun body(e: KtExpression, returns: Boolean): IrNode {
        val lines = (e as? KtBlockExpression)?.statements ?: listOf(e)
        return node(
            e,
            "block",
            "lines" to
                lines.mapIndexed { i, line ->
                    if (returns && i == lines.lastIndex && line !is KtReturnExpression && line !is KtThrowExpression)
                        node(line, "return", "value" to value(line))
                    else statement(line)
                })
    }

    fun statement(e: KtExpression): IrNode =
        when (e) {
            is KtBlockExpression -> body(e, false)
            is KtReturnExpression -> node(e, "return", "value" to e.returnedExpression?.let(::value))
            is KtProperty -> {
                if (e.hasDelegate()) fail(e, "local delegate")
                val field = ir.field(e) ?: fail(e, "missing local type")
                node(
                    e,
                    "local",
                    "name" to ir.name(e),
                    "type" to ir.type(e, field.type),
                    "mutable" to e.isVar,
                    "value" to e.initializer?.let(::value))
            }
            is KtIfExpression ->
                node(
                    e,
                    "if",
                    "test" to value(e.condition!!),
                    "yes" to statement(e.then!!),
                    "no" to e.`else`?.let(::statement))
            is KtWhenExpression -> whenNode(e, false)
            is KtWhileExpression -> node(e, "while", "test" to value(e.condition!!), "body" to statement(e.body!!))
            is KtForExpression -> {
                val p = e.loopParameter ?: fail(e, "destructuring loop")
                val range = e.loopRange!!
                val plain = range as? KtBinaryExpression
                val op = plain?.operationReference?.text
                val loop =
                    if (plain != null && op in setOf("until", "..", "..<", "downTo"))
                        node(plain, "range", "operator" to op, "from" to value(plain.left!!), "to" to value(plain.right!!))
                    else value(range)
                node(e, "for", "param" to ir.name(p), "range" to loop, "body" to statement(e.body!!))
            }
            is KtBreakExpression -> node(e, "break")
            is KtContinueExpression -> node(e, "continue")
            is KtNamedFunction -> ir.function(e)
            is KtTryExpression ->
                node(
                    e,
                    "try",
                    "body" to statement(e.tryBlock),
                    "catches" to
                        e.catchClauses.map { clause ->
                            val param = clause.catchParameter!!
                            node(
                                clause,
                                "catch",
                                "name" to param.name!!,
                                "type" to ir.types.source(param.typeReference!!),
                                "body" to statement(clause.catchBody!!))
                        },
                    "finally" to e.finallyBlock?.let { statement(it.finalExpression) })
            else -> node(e, "do", "value" to value(e))
        }

    fun whenNode(e: KtWhenExpression, expression: Boolean, emit: (KtExpression) -> IrNode = ::value): IrNode {
        if (e.subjectVariable != null) fail(e, "when subject declaration")
        return node(
            e,
            "when",
            "subject" to e.subjectExpression?.let(::value),
            "branches" to
                e.entries.map { entry ->
                    val branch = entry.expression ?: fail(entry, "missing branch")
                    node(
                        entry,
                        "case",
                        "else" to entry.isElse,
                        "tests" to
                            entry.conditions.map { cond ->
                                value(
                                    (cond as? KtWhenConditionWithExpression)?.expression
                                        ?: fail(cond, "expected value or condition"))
                            },
                        "body" to (if (expression) emit(branch) else statement(branch)))
                })
    }

    fun value(e: KtExpression): IrNode {
        if (e is KtNameReferenceExpression)
            ir.ui?.local(e)?.let {
                return it
            }
        if (e is KtCallExpression)
            ir.ui?.special(e)?.let {
                return it
            }
        val item = expression(e)
        if (e is KtConstantExpression || e is KtStringTemplateExpression || item["op"] == "classRef") return item
        val hint = ir.inferred(e) ?: return item
        return item + ("hint" to hint)
    }

    private fun expression(e: KtExpression): IrNode =
        when (e) {
            is KtBinaryExpressionWithTypeRHS ->
                node(
                    e,
                    "cast",
                    "type" to ir.types.source(e.right!!),
                    "value" to value(e.left),
                    "safe" to (e.operationReference.text == "as?"))
            is KtIsExpression ->
                node(
                    e,
                    "is",
                    "type" to ir.types.source(e.typeReference!!),
                    "value" to value(e.leftHandSide),
                    "negated" to e.isNegated)
            is KtParenthesizedExpression -> value(e.expression!!)
            is KtConstantExpression -> literal(e)
            is KtNameReferenceExpression -> read(e)
            is KtStringTemplateExpression -> {
                val pieces =
                    e.entries.map { part ->
                        part.expression?.let(::value)
                            ?: node(
                                part,
                                "string",
                                "value" to ((part as? KtEscapeStringTemplateEntry)?.unescapedValue ?: part.text))
                    }
                if (pieces.all { it["op"] == "string" })
                    node(e, "string", "value" to pieces.joinToString("") { it["value"] as String })
                else node(e, "concat", "pieces" to pieces)
            }
            is KtIfExpression ->
                node(
                    e,
                    "choose",
                    "test" to value(e.condition!!),
                    "yes" to value(e.then!!),
                    "no" to value(e.`else` ?: fail(e, "if expression needs an else clause")))
            is KtWhenExpression -> whenNode(e, true)
            is KtBlockExpression -> {
                val lines = e.statements
                if (lines.isEmpty()) fail(e, "empty value block")
                node(e, "blockValue", "lines" to lines.dropLast(1).map(::statement), "value" to value(lines.last()))
            }
            is KtBinaryExpression -> {
                val right = e.right!!
                val op = e.operationReference.text
                if (op !in
                    setOf(
                        "+",
                        "-",
                        "*",
                        "/",
                        "%",
                        "==",
                        "!=",
                        "===",
                        "!==",
                        ">",
                        "<",
                        ">=",
                        "<=",
                        "&&",
                        "||",
                        "?:",
                        "=",
                        "+=",
                        "-=",
                        "*=",
                        "/=",
                        "%=",
                        "and",
                        "or",
                        "xor",
                        "shl",
                        "shr",
                        "ushr",
                        "to"))
                    fail(e, "operator $op")
                val access = ir.library[ir.span(e)]
                val operator =
                    when {
                        op == "/" &&
                            (access?.result as? ClassType)?.classifier?.key in setOf("kotlin.Int", "kotlin.Long") -> "~/"
                        op == "+" && access?.callable == "kotlin.collections.plus" -> {
                            val operand = (access.parameters.singleOrNull() as? ClassType)?.classifier?.key
                            if (operand in setOf("kotlin.collections.Iterable", "kotlin.Array")) "concatList"
                            else "listPlus"
                        }
                        else -> op
                    }
                node(
                    e,
                    "binary",
                    "operator" to operator,
                    "left" to value(e.left!!),
                    "right" to if (right is KtReturnExpression) statement(right) else value(right))
            }
            is KtPostfixExpression ->
                node(e, "post", "operator" to e.operationReference.text, "value" to value(e.baseExpression!!))
            is KtPrefixExpression ->
                node(e, "pre", "operator" to e.operationReference.text, "value" to value(e.baseExpression!!))
            is KtArrayAccessExpression ->
                node(
                    e,
                    "index",
                    "receiver" to value(e.arrayExpression!!),
                    "index" to value(e.indexExpressions.singleOrNull() ?: fail(e, "multiple indexes")))
            is KtCallableReferenceExpression -> reference(e)
            is KtCallExpression -> call(e)
            is KtDotQualifiedExpression,
            is KtSafeQualifiedExpression -> {
                val access = e as KtQualifiedExpression
                val receiver = qualifier(access.receiverExpression) ?: value(access.receiverExpression)
                val safe = access is KtSafeQualifiedExpression
                when (val s = access.selectorExpression) {
                    is KtNameReferenceExpression -> read(s, receiver, safe)
                    is KtCallExpression -> call(s, receiver, safe)
                    else -> fail(e, "missing selector")
                }
            }
            is KtLambdaExpression -> lambda(e)
            is KtThisExpression -> node(e, "this")
            is KtSuperExpression -> node(e, "super")
            is KtThrowExpression -> node(e, "throw", "value" to value(e.thrownExpression!!))
            else -> fail(e, "unsupported expression ${e.javaClass.simpleName}")
        }

    private fun literal(e: KtConstantExpression): IrNode {
        val raw = e.text.replace("_", "")
        return when (e.node.firstChildNode.elementType) {
            KtTokens.INTEGER_LITERAL -> {
                val digits = raw.removeSuffix("L")
                val number =
                    when {
                        digits.startsWith("0x", true) -> digits.drop(2).toLongOrNull(16)
                        digits.startsWith("0b", true) -> digits.drop(2).toLongOrNull(2)
                        else -> digits.toLongOrNull()
                    } ?: fail(e, "integer outside the supported range")
                node(e, "int", "value" to number.toString())
            }
            KtTokens.FLOAT_LITERAL -> node(e, "double", "value" to raw.removeSuffix("F").removeSuffix("f").toDouble())
            else ->
                when (raw) {
                    "true",
                    "false" -> node(e, "bool", "value" to (raw == "true"))
                    "null" -> node(e, "null")
                    else -> fail(e, "literal ${e.text}")
                }
        }
    }

    private fun qualifier(e: KtExpression): IrNode? {
        if (e !is KtNameReferenceExpression) return null
        val resolved = ir.declaration(e)
        val cls = resolved as? KtClass ?: if (resolved == null && ir.origin(e) == null) ir.types.classFor(e) else null
        if (cls == null) return null
        return node(e, "classRef", "type" to ir.types.classType(cls))
    }

    private fun read(e: KtNameReferenceExpression, receiver: IrNode? = null, safe: Boolean = false): IrNode {
        val target = ir.declaration(e)
        val site = ir.site(e)
        val raw = e.getReferencedName()
        if (receiver == null)
            ir.bindingProperty(e)?.let { (lib, name) ->
                return node(e, "read", "name" to name, "unit" to lib)
            }
        if (target is KtProperty && ir.types.header(target.containingKtFile) && target.isTopLevel && receiver == null)
            return node(e, "native", "target" to ir.types.symbol(target), "get" to true)
        val name = if (target != null) ir.name(target) else ir.identifier(e, raw)
        val key = if (name == "size" && site?.callable?.startsWith("kotlin.collections.") == true) "length" else name
        return node(
            e,
            "read",
            "name" to key,
            "receiver" to receiver,
            "safe" to safe,
            "unit" to target?.takeIf { it.parent is KtFile }?.let(ir::unit),
            "symbol" to site?.callable)
    }

    private fun reference(e: KtCallableReferenceExpression): IrNode {
        val prop = ir.handle(e)
        val target = ir.declaration(e.callableReference) ?: ir.declaration(e)
        val name = target?.let(ir::name) ?: e.callableReference.getReferencedName()
        val receiver = e.receiverExpression?.let { qualifier(it) ?: value(it) }
        if (prop == null)
            return node(
                e,
                "tearOff",
                "name" to name,
                "receiver" to receiver,
                "unit" to target?.takeIf { it.parent is KtFile }?.let(ir::unit))
        if (prop.type.receivers.isNotEmpty()) fail(e, "bind the receiver before taking a property reference")
        return node(
            e,
            "reference",
            "name" to name,
            "receiver" to receiver,
            "type" to ir.type(e, prop.type.value),
            "write" to prop.type.writable,
            "unit" to target?.takeIf { it.parent is KtFile }?.let(ir::unit))
    }

    fun lambda(e: KtLambdaExpression): IrNode {
        val shape = ir.shape(e) ?: fail(e, "missing lambda signature")
        val result = ir.type(e, shape.result)
        val params =
            if (!e.functionLiteral.hasParameterSpecification() && shape.parameters.size == 1)
                listOf(node(e, "param", "name" to "it", "type" to ir.type(e, shape.parameters.single())))
            else ir.parameters(e, e.valueParameters, shape)
        return node(
            e,
            "lambda",
            "params" to params,
            "type" to result,
            "async" to shape.suspending,
            "body" to body(e.bodyExpression!!, result.name != "kotlin.Unit"))
    }

    fun arguments(args: List<ValueArgument>, owner: KtNamedDeclaration? = null, binding: Boolean = false): List<IrNode> {
        val params =
            when (owner) {
                is KtClass -> owner.primaryConstructorParameters
                is KtNamedFunction -> owner.valueParameters
                else -> emptyList()
            }
        val inherited = (owner as? KtNamedFunction)?.let(ir.types::inherited)
        var position = 0
        return args.mapIndexed { index, arg ->
            if (arg.getSpreadElement() != null) fail(arg.asElement(), "spread argument")
            val key = arg.getArgumentName()?.asName?.asString()
            val slot =
                when {
                    key != null -> params.indexOfFirst { it.name == key }
                    arg is KtLambdaArgument -> params.lastIndex
                    else -> index
                }
            val declared = params.getOrNull(slot)
            val named =
                (owner?.flag("DartNamed") == true ||
                    declared?.flag("DartNamed") == true ||
                    inherited?.flag("DartNamed") == true ||
                    inherited?.valueParameters?.getOrNull(slot)?.flag("DartNamed") == true)
            val label =
                when {
                    binding -> key
                    named && declared != null -> ir.name(declared)
                    declared != null -> {
                        if (slot != position++) fail(arg.asElement(), "reordered positional argument")
                        null
                    }
                    else -> key
                }
            node(arg.asElement(), "arg", "key" to label, "value" to value(arg.getArgumentExpression()!!))
        }
    }

    private fun call(e: KtCallExpression, receiver: IrNode? = null, safe: Boolean = false): IrNode {
        val callee = e.calleeExpression as? KtNameReferenceExpression ?: fail(e, "indirect callee")
        val site = ir.site(e)
        val callable = site?.callable ?: ir.library[ir.span(e)]?.callable
        val fn = ir.declaration(e)
        val result = site?.result as? ClassType
        val binding = ir.binding(e) ?: if (receiver == null) ir.bindingConstructor(e, result?.classifier?.key) else null
        val raw = callee.getReferencedName()
        val cls =
            when {
                fn is KtClass -> fn
                fn is KtConstructor<*> -> fn.getContainingClassOrObject() as? KtClass
                result != null &&
                    (callable == result.classifier.key || raw == result.classifier.key.substringAfterLast('.')) ->
                    ir.types.classes[result.classifier.key]
                else -> null
            }
        val types =
            e.typeArguments
                .map { it.typeReference?.let(ir.types::source) ?: IrType("kotlin.Any", nullable = true) }
                .ifEmpty {
                    when {
                        binding != null && binding == ir.bindingConstructor(e, result?.classifier?.key) ->
                            result?.let { ir.type(e, it).args }.orEmpty()
                        binding != null || fn == null && callable?.startsWith("dart.") == true ->
                            site?.typeArguments.orEmpty().map { ir.type(e, it) }
                        fn is KtNamedFunction && fn.receiverTypeReference == null && fn.typeParameters.isNotEmpty() ->
                            site?.typeArguments.orEmpty().map { ir.type(e, it) }
                        else -> emptyList()
                    }
                }
        if (fn is KtNamedFunction) {
            ir.content(fn)?.let { spec ->
                val target = ir.types.symbol(fn).copy(name = spec.target)
                return requireNotNull(ir.ui).compose(spec.bind(ir, e, fn), target, types)
            }
        }
        if (cls != null && binding == null && receiver == null) {
            val private =
                !ir.types.header(cls.containingKtFile) &&
                    cls.primaryConstructor?.hasModifier(KtTokens.PRIVATE_KEYWORD) == true
            // An Analyzer factory can share its name and result type with an
            // interface. Its named arguments live on the callable, not on the type.
            val args = arguments(e.valueArguments, fn as? KtNamedFunction ?: cls)
            val t = if (result != null) ir.type(e, result) else ir.types.classType(cls, types)
            return node(e, "new", "type" to t, "key" to if (private) "_" else "", "args" to args)
        }
        val name = binding?.second ?: fn?.let(ir::name) ?: ir.identifier(callee, raw)
        val args = arguments(e.valueArguments, fn, binding != null)
        if (fn is KtNamedFunction &&
            ir.types.header(fn.containingKtFile) &&
            fn.isTopLevel &&
            receiver == null &&
            fn.containingKtFile.name != "sdk/Interop.kt") {
            return node(
                e,
                "native",
                "target" to ir.types.symbol(fn),
                "args" to args,
                "types" to types,
                "suspend" to fn.hasModifier(KtTokens.SUSPEND_KEYWORD))
        }
        val builtin = fn?.containingKtFile?.name == "sdk/Interop.kt" && receiver == null
        val kind =
            when {
                binding != null -> "import"
                receiver != null -> "invoke"
                builtin -> "builtin"
                fn is KtNamedFunction && fn.isTopLevel -> "static"
                callable?.endsWith(".invoke") == true || fn is KtProperty || fn is KtParameter -> "callback"
                callable?.startsWith("kotlin.") == true -> "builtin"
                fn is KtNamedFunction -> "method"
                else -> fail(e, "unmapped call $name (${callable ?: "unresolved"})")
            }
        val type =
            if (kind == "builtin" && callable?.startsWith("kotlin.collections.") == true)
                site?.result?.let { ir.type(e, it) }
            else null
        return node(
            e,
            kind,
            "name" to name,
            "receiver" to receiver,
            "safe" to safe,
            "symbol" to callable,
            "library" to binding?.first,
            "unit" to fn?.takeIf { it.parent is KtFile }?.let(ir::unit),
            "args" to args,
            "type" to type,
            "types" to types,
            "suspend" to (site?.suspending == true))
    }
}
