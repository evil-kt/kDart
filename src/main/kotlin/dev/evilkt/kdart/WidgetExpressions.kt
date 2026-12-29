package dev.evilkt.kdart

import dev.evilkt.kmr.jvm.splitModifiers
import dev.evilkt.kmr.type.ClassType
import dev.evilkt.kmr.type.KType
import org.jetbrains.kotlin.psi.*

internal class WidgetOp(
    val site: KtCallExpression,
    val fn: KtNamedFunction,
    val args: Map<String, KtExpression>,
    val customName: String?
) {
    val name = requireNotNull(fn.name)
    val builtin = name.takeIf { customName == null }
    operator fun get(key: String) = args.getValue(key)

    private fun KtModifierListOwner.labels(annotation: String): List<String> =
        annotationEntries.firstOrNull { it.shortName?.asString() == annotation }?.valueArguments?.map {
            requireNotNull(it.getArgumentExpression()).text.removeSurrounding("\"")
        }.orEmpty()

    /** Layout aliases have fixed presentation defaults, but use the same
     * receiver and child collection rules as imported containers. */
    fun <V> layout(
        children: (WidgetParent, (V) -> V) -> V,
        value: (KtExpression) -> V,
        pixels: (KtExpression) -> V,
        constant: (String) -> V,
        construct: (String, Map<String, V>) -> V
    ): V? {
        if (customName != null) return null
        val labels = fn.labels("UiLayout")
        val target = labels.firstOrNull() ?: return null
        val block = fn.valueParameters.single { it.name == "content" }
        val type = block.typeReference!!.typeElement as KtFunctionType
        val scope = WidgetParent.of(type.receiverTypeReference!!.text)
        val node = children(scope) { items ->
            val params = linkedMapOf("children" to items)
            labels.getOrNull(1)?.takeIf { it.isNotEmpty() }?.let { params["mainAxisSize"] = constant(it) }
            for (parameter in fn.valueParameters) {
                if (parameter == block) continue
                val arg = args[parameter.name] ?: continue
                val key = parameter.labels("UiParam").firstOrNull() ?: parameter.name!!
                params[key] = if (parameter.typeReference?.text == "Int") pixels(arg) else value(arg)
            }
            construct(target, params)
        }
        return labels.getOrNull(2)?.let { construct(it, mapOf("child" to node)) } ?: node
    }
}

internal enum class WidgetParent {
    FLEX, STACK, PLAIN;

    companion object {
        fun of(scope: String) = when (scope.substringAfterLast('.')) {
            "FlexScope" -> FLEX
            "StackScope" -> STACK
            else -> PLAIN
        }
    }
}

/** Both backends consume the same FIR-resolved node and modifier chain. */
internal class WidgetExpressions(
    private val model: DartSourceModel,
    private val resolve: (KtCallExpression) -> WidgetOp?,
    private val declaration: (KtCallExpression) -> KtNamedFunction?
) {
    private val sites = model.model.calls.groupBy { it.use }
    private val concreteRoots = mutableSetOf<KtExpression>()

    fun restricted(site: KtCallExpression) = site in concreteRoots

    fun isContent(lambda: KtLambdaExpression): Boolean {
        val arg = lambda.parent as? KtValueArgument ?: return false
        val site = (arg.parent as? KtCallExpression) ?: (arg.parent.parent as? KtCallExpression) ?: return false
        val op = resolve(site)
        if (op != null) return op.args["content"] == lambda
        val ref = model.callAt(site) ?: return false
        if (model.isSlot(ref)) return true
        val signature = declaration(site)?.let(model::content) ?: return false
        if (arg is KtLambdaArgument) return true
        return signature.isContentArgument(arg.getArgumentName()?.asName?.asString() ?: return false)
    }

    fun chain(expr: KtExpression) = splitModifiers(expr) { selector ->
        resolve(selector)?.takeIf { it.fn.receiverTypeReference != null }
    }

    data class Node(val base: KtExpression, val operation: WidgetOp?, val modifiers: List<WidgetOp>)

    private fun result(expr: KtExpression): KType? {
        val selector = (expr as? KtQualifiedExpression)?.selectorExpression ?: expr
        val ref = (selector as? KtCallExpression)?.calleeExpression ?: selector
        val call = sites[model.span(ref)]?.firstOrNull()
        val expressionType = model.model.expressionTypes[model.span(expr)]
        return if ((expressionType as? ClassType)?.classifier?.key == "kotlin.Unit")
            call?.result ?: expressionType else expressionType ?: call?.result
    }

    fun node(expr: KtExpression, parent: WidgetParent): Node {
        val (base, modifiers) = chain(expr)
        val op = (base as? KtCallExpression)?.let(resolve)
        if (op?.fn?.flag("UiIdentity") == true) {
            val value = node(op.args.values.single(), parent)
            return checked(value.copy(modifiers = value.modifiers + modifiers), parent)
        }
        return checked(Node(base, op, modifiers), parent)
    }

    /** Generic Kotlin modifiers keep the receiver type for chaining. Their
     * actual wrapper is a Widget, so it cannot fill a narrower Dart slot. */
    fun requireUnwrapped(expr: KtExpression) {
        val (base, modifiers) = chain(expr)
        if (modifiers.isNotEmpty())
            model.unsupported(expr, "a Widget wrapper would erase the required slot type")
        concreteRoots.add((base as? KtQualifiedExpression)?.selectorExpression ?: base)
        when (base) {
            is KtWhenExpression -> base.entries.forEach { it.expression?.let(::requireUnwrapped) }
            is KtIfExpression -> {
                base.then?.let(::requireUnwrapped)
                base.`else`?.let(::requireUnwrapped)
            }
            is KtBlockExpression -> base.statements.lastOrNull()?.let(::requireUnwrapped)
        }
    }

    private fun checked(node: Node, parent: WidgetParent): Node {
        val (base, op, modifiers) = node
        if (op != null || base is KtWhenExpression || base is KtIfExpression) return node
        val type = result(base)
        if (!model.isWidget(type)) {
            val actual = (type as? ClassType)?.classifier?.key ?: type
            model.unsupported(base, "expected a non-null Widget expression, found $actual")
        }
        val (required, raw) = model.placement(checkNotNull(type)) ?: return node
        if (parent != required) model.unsupported(base, "$raw requires a direct $required parent")
        modifiers.firstOrNull { it.builtin != "id" }?.let {
            model.unsupported(it.site, "apply layout modifiers inside $raw")
        }
        return node
    }
}
