package dev.evilkt.kdart

import dev.evilkt.kmr.type.*
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.*

/** Lower the structured expressions shared by ordinary Kotlin and view bodies. */
internal class DartBodies(private val lang: DartLanguage) {
    private val out
        get() = lang.out

    private fun expr(node: KtExpression) = out.expr(node)

    private fun stmt(node: KtExpression) = out.statement(node)

    private fun name(node: KtNamedDeclaration) = out.identifier(node, node.name)

    fun statement(node: KtExpression): String? =
        when (node) {
            is KtProperty -> {
                if (node.hasDelegate()) out.unsupported(node, "local delegate")
                val value = node.initializer
                val type = node.typeReference?.let(lang::sourceType)
                val decl = if (node.isVar) type ?: "var" else "final" + (type?.let { " $it" } ?: "")
                val key = name(node)
                if (value == null) "$decl $key;"
                else if (value is KtBinaryExpression &&
                    value.operationToken == KtTokens.ELVIS &&
                    value.right is KtReturnExpression) {
                    "$decl $key = ${expr(value.left!!)}; if ($key == null) ${stmt(value.right!!)}"
                } else "$decl $key = ${expr(value)};"
            }
            is KtNamedFunction -> lang.function(node)
            is KtForExpression -> {
                val variable = name(node.loopParameter ?: out.unsupported(node, "use a single loop variable"))
                val input = node.loopRange!!
                val body = stmt(node.body!!)
                val range = input as? KtBinaryExpression
                if (range != null && range.operationReference.text in setOf("until", "..", "..<", "downTo")) {
                    val limit = "_end${node.textOffset}"
                    val down = range.operationReference.text == "downTo"
                    val test =
                        when (range.operationReference.text) {
                            ".." -> "<="
                            "downTo" -> ">="
                            else -> "<"
                        }
                    val step = if (down) "--" else "++"
                    "for (var $variable = ${expr(range.left!!)}, $limit = ${expr(range.right!!)}; $variable $test $limit; $variable$step) { $body }"
                } else "for (final $variable in ${expr(input)}) { $body }"
            }
            is KtWhileExpression -> "while (${expr(node.condition!!)}) { ${stmt(node.body!!)} }"
            is KtContinueExpression -> "continue;"
            is KtBreakExpression -> "break;"
            is KtTryExpression ->
                buildString {
                    append("try { ${stmt(node.tryBlock)} }")
                    for (clause in node.catchClauses) {
                        val param = clause.catchParameter!!
                        val exception = lang.sourceType(param.typeReference!!)
                        val local = if (param.name == "_") "_" else name(param)
                        val on = if (exception == "Object") "" else "on $exception "
                        append(" ${on}catch ($local) { ${stmt(clause.catchBody!!)} }")
                    }
                    node.finallyBlock?.let { append(" finally { ${stmt(it.finalExpression)} }") }
                }
            is KtReturnExpression ->
                if (node.getTargetLabel() != null) {
                    "return" + (node.returnedExpression?.let { " " + expr(it) } ?: "") + ";"
                } else null
            else -> null
        }

    fun lambda(node: KtLambdaExpression, wantValue: Boolean? = null, async: Boolean = false): String {
        val shape = lang.shape(node)
        val params =
            node.valueParameters
                .map { if (it.name == "_") "_" else name(it) }
                .ifEmpty {
                    if (shape?.parameters?.size == 1 && !node.functionLiteral.hasParameterSpecification()) listOf("it")
                    else emptyList()
                }
        val value = wantValue ?: (shape != null && (shape.result as? ClassType)?.classifier?.key != "kotlin.Unit")
        val parts = node.bodyExpression!!.statements
        val arguments = params.joinToString(", ", "(", ")") + if (async) " async" else ""
        if (parts.size == 1 &&
            parts[0] !is KtReturnExpression &&
            parts[0] !is KtProperty &&
            parts[0] !is KtLoopExpression &&
            parts[0] !is KtTryExpression &&
            parts[0] !is KtNamedFunction &&
            parts[0] !is KtWhenExpression &&
            (parts[0] !is KtIfExpression || (parts[0] as KtIfExpression).`else` != null) &&
            (parts[0] as? KtBinaryExpression)?.operationReference?.text !in setOf("=", "+=", "-=")) {
            return "$arguments => ${expr(parts[0])}"
        }
        val body =
            parts.mapIndexed { i, part ->
                if (i == parts.lastIndex &&
                    value &&
                    part !is KtReturnExpression &&
                    part !is KtThrowExpression &&
                    part !is KtProperty &&
                    part !is KtLoopExpression)
                    "return ${expr(part)};"
                else stmt(part)
            }
        return "$arguments { ${body.joinToString(" ")} }"
    }

    private fun args(node: KtCallExpression): String =
        node.valueArguments.joinToString {
            if (it.isSpread || it.isNamed()) out.unsupported(node, "use positional arguments for this call")
            expr(it.getArgumentExpression()!!)
        }

    private fun typeArgs(node: KtCallExpression, infer: Boolean = true): String {
        val args = lang.typeArgs(node)
        if (args.isNotEmpty() || !infer) return args
        val type = lang.site(node)?.result as? ClassType ?: return ""
        return type.arguments.takeIf { it.isNotEmpty() }?.joinToString(", ", "<", ">") { out.type(node, it) }.orEmpty()
    }

    fun freeCall(node: KtCallExpression, name: String): String? {
        val site = lang.site(node)
        val symbol = site?.callable ?: out.library[out.span(node)]?.callable
        if (symbol == "kotlin.collections.listOf" ||
            symbol == "kotlin.collections.mutableListOf" ||
            symbol == "kotlin.collections.emptyList" ||
            symbol == "kotlin.collections.arrayListOf") {
            val type = typeArgs(node)
            return if (lang.inConstant) "const $type[${args(node)}]" else "$type[${args(node)}]"
        }
        if (symbol in setOf("kotlin.collections.emptySet", "kotlin.collections.setOf", "kotlin.collections.mutableSetOf")) {
            return (if (lang.inConstant) "const " else "") + typeArgs(node) + "{${args(node)}}"
        }
        if (symbol in
            setOf(
                "kotlin.collections.mapOf",
                "kotlin.collections.emptyMap",
                "kotlin.collections.mutableMapOf",
                "kotlin.collections.linkedMapOf")) {
            val fields =
                node.valueArguments.joinToString { arg ->
                    val pair =
                        arg.getArgumentExpression() as? KtBinaryExpression ?: out.unsupported(node, "use key to value")
                    if (pair.operationReference.text != "to") out.unsupported(node, "expected a pair")
                    "${expr(pair.left!!)}: ${expr(pair.right!!)}"
                }
            return (if (lang.inConstant) "const " else "") + typeArgs(node) + "{$fields}"
        }
        if (symbol == "kotlin.error") return "throw StateError(${args(node)})"
        if (name == "rethrowError" && symbol == "kdart.rethrowError") return "rethrow"
        val property = lang.bound(node)
        if (property is KtProperty || property is KtParameter)
            return "${lang.targetName(property as KtNamedDeclaration)}(${args(node)})"
        if (symbol?.endsWith(".invoke") == true) return "${out.identifier(node,name)}(${args(node)})"
        return null
    }

    private fun branch(node: KtExpression): String {
        if (node !is KtBlockExpression) return expr(node)
        if (node.statements.size == 1) return expr(node.statements.single())
        val prefix = node.statements.dropLast(1).joinToString(" ", transform = ::stmt)
        return "(() { $prefix return ${expr(node.statements.last())}; })()"
    }

    fun expression(node: KtExpression): String? =
        when (node) {
            is KtNameReferenceExpression -> lang.reference(node)
            is KtLambdaExpression -> lambda(node)
            is KtThrowExpression -> "throw ${expr(node.thrownExpression!!)}"
            is KtSuperExpression -> "super"
            is KtIfExpression -> {
                val no = node.`else` ?: out.unsupported(node, "if expression requires an else value")
                "(${expr(node.condition!!)} ? ${branch(node.then!!)} : ${branch(no)})"
            }
            is KtPostfixExpression ->
                if (node.operationToken == KtTokens.EXCLEXCL) "(${expr(node.baseExpression!!)})!" else null
            is KtBinaryExpressionWithTypeRHS -> {
                val type = lang.sourceType(node.right!!)
                val left = expr(node.left)
                if (node.operationReference.text == "as?") "((Object? v) => v is $type ? v : null)($left)"
                else "($left as $type)"
            }
            is KtIsExpression ->
                "(${expr(node.leftHandSide)} ${if(node.isNegated) "is!" else "is"} ${lang.sourceType(node.typeReference!!)})"
            is KtBinaryExpression ->
                when (node.operationReference.text) {
                    "===",
                    "!==" ->
                        (if (node.operationReference.text == "!==") "!" else "") +
                            "identical(${expr(node.left!!)},${expr(node.right!!)})"
                    "and",
                    "or",
                    "shl",
                    "shr",
                    "xor" -> {
                        val op =
                            mapOf("and" to "&", "or" to "|", "shl" to "<<", "shr" to ">>", "xor" to "^")
                                .getValue(node.operationReference.text)
                        "(${expr(node.left!!)} $op ${expr(node.right!!)})"
                    }
                    "%" -> "(${expr(node.left!!)}).remainder(${expr(node.right!!)})"
                    else -> null
                }
            is KtCallableReferenceExpression ->
                if (out.model.propertyReferences.any { it.use == out.span(node) }) null
                else {
                    val r = node.receiverExpression?.let { expr(it) + "." }.orEmpty()
                    val target = lang.bound(node.callableReference) ?: lang.bound(node)
                    if (target != null) lang.use(target)
                    val id =
                        if (target is KtNamedFunction) out.symbol(out.span(target)) ?: lang.targetName(target)
                        else node.callableReference.getReferencedName()
                    r + id
                }
            is KtDotQualifiedExpression,
            is KtSafeQualifiedExpression -> qualified(node as KtQualifiedExpression)
            else -> null
        }

    private fun qualified(node: KtQualifiedExpression): String? {
        val selector = node.selectorExpression ?: return null
        val raw = expr(node.receiverExpression)
        val safe = node is KtSafeQualifiedExpression
        val receiver = raw + if (safe) "?." else "."
        val info = lang.site(selector)
        val native = out.library[out.span(node)]?.callable ?: info?.callable.orEmpty()
        val bound = lang.bound(selector)
        if (selector is KtNameReferenceExpression) {
            val property = selector.getReferencedName()
            val value =
                when {
                    native.startsWith("kotlin.collections.") && property == "size" -> "length"
                    native.startsWith("kotlin.collections.") && property == "lastIndex" -> return "($raw.length - 1)"
                    native.startsWith("kotlin.collections.") && property == "entries" -> "entries"
                    bound is KtProperty -> lang.targetName(bound)
                    bound is KtParameter -> lang.targetName(bound)
                    else -> out.identifier(selector, property)
                }
            return receiver + value
        }
        if (selector !is KtCallExpression) return null
        val name = (selector.calleeExpression as? KtNameReferenceExpression)?.getReferencedName() ?: return null
        if (bound is KtNamedFunction) {
            if (bound.receiverTypeReference != null && !lang.header(bound.containingKtFile)) return null
            return lang.invoke(selector, bound, lang.targetName(bound), receiver)
        }
        val args by lazy { args(selector) }
        if (native.startsWith("kotlin.Function") && native.endsWith(".invoke") && name != "invoke") {
            return receiver + out.identifier(selector, name) + "($args)"
        }
        if (name == "toString" && selector.valueArguments.isEmpty()) return receiver + "toString()"
        if (!native.startsWith("kotlin.") && !native.startsWith("java.")) {
            if (bound is KtProperty || info != null || out.target(selector) != null)
                return receiver + name + lang.typeArgs(selector) + "($args)"
            return null
        }
        val method =
            when (name) {
                "invoke" -> "call($args)"
                "toInt",
                "toLong" -> "toInt()"
                "toDouble",
                "toFloat" -> "toDouble()"
                "trim",
                "toString",
                "startsWith",
                "endsWith",
                "substring",
                "indexOf",
                "lastIndexOf",
                "contains",
                "containsKey",
                "remove",
                "clear",
                "add",
                "addAll",
                "removeAt",
                "removeLast",
                "toList",
                "toSet",
                "compareTo",
                "split",
                "trimLeft" -> "$name($args)"
                "replace" -> "replaceAll($args)"
                "replaceFirst" -> "replaceFirst($args)"
                "lowercase" -> "toLowerCase()"
                "uppercase" -> "toUpperCase()"
                "isEmpty",
                "isNotEmpty",
                "first",
                "last",
                "single" -> name
                "isBlank" -> "trim().isEmpty"
                "isNotBlank" -> "trim().isNotEmpty"
                "trimStart" -> "trimLeft()"
                "trimEnd" -> "trimRight()"
                "firstOrNull" -> if (selector.valueArguments.isEmpty()) "firstOrNull" else "where($args).firstOrNull"
                "lastOrNull" -> if (selector.valueArguments.isEmpty()) "lastOrNull" else "where($args).lastOrNull"
                "indexOfFirst" -> "indexWhere($args)"
                "indexOfLast" -> "lastIndexWhere($args)"
                "filter" -> "where($args).toList(growable: false)"
                "map" -> "map($args).toList(growable: false)"
                "count" -> if (selector.valueArguments.isEmpty()) "length" else "where($args).length"
                "any" -> if (selector.valueArguments.isEmpty()) "isNotEmpty" else "any($args)"
                "all" -> "every($args)"
                "drop" -> "skip($args).toList(growable: false)"
                "take" -> "take($args).toList(growable: false)"
                "subList" -> "sublist($args)"
                "toMutableList" -> "toList()"
                "coerceIn" -> "clamp($args)"
                "joinToString" -> "join($args)"
                else -> return null
            }
        return receiver + method
    }
}
