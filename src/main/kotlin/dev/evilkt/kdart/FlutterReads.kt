package dev.evilkt.kdart

import dev.evilkt.kmr.compiler.Span
import dev.evilkt.kmr.type.ClassDeclaration
import dev.evilkt.kmr.type.ClassType
import dev.evilkt.kmr.type.PropertyDeclaration
import dev.evilkt.kmr.type.propertyReferenceType
import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.psi.*

/**
 * Decide which evaluation sites can read a signal. Only resolved declarations
 * count: a local shadowing a field, a property handle and a callback body are
 * different from a read. Runtime collection picks the actual path taken.
 */
internal class FlutterReads(
    private val out: DartSourceModel,
    private val inspected: (Span) -> Unit = {}
) {
    private val properties = out.model.properties.associateBy { it.origin }
    private val access = out.model.libraryAccesses.associateBy { it.use }
    private val declarations = mutableMapOf<Span, KtDeclaration>()
    private val usages = out.model.references.groupBy({ it.target }, { it.use })
    private val callbackOrigins = out.model.files.flatMap { it.declarations }.filterIsInstance<ClassDeclaration>()
        .flatMap { it.declarations }.filterIsInstance<PropertyDeclaration>()
        .filter { (it.result as? ClassType)?.classifier?.key == "kotlin.Function0" }
        .mapNotNull { out.model.origins[it.id] }.toSet()
    private val locals = mutableMapOf<Span, String>()
    private val visiting = mutableSetOf<Span>()

    fun register(index: Map<Span, KtNamedDeclaration>) {
        for ((span, decl) in index) if (decl is KtNamedFunction || decl is KtProperty) declarations[span] = decl
    }

    fun register(file: KtFile) {
        file.accept(object : KtTreeVisitorVoid() {
            override fun visitNamedFunction(function: KtNamedFunction) {
                declarations[out.span(function)] = function
                super.visitNamedFunction(function)
            }
            override fun visitProperty(property: KtProperty) {
                declarations[out.span(property)] = property
                super.visitProperty(property)
            }
        })
    }

    fun localSlot(node: KtNameReferenceExpression) = out.target(node)?.let(locals::get)
    fun local(node: KtNameReferenceExpression) = localSlot(node)?.let { "$it.value" }

    private inline fun inspect(target: Span?, cycle: Boolean = false, test: (KtExpression) -> Boolean): Boolean {
        if (target == null) return false
        // Reading a helper body (also transitively) makes the caller's lowering
        // depend on that body even if the Kotlin signature is unchanged.
        val body = when (val source = declarations[target]) {
            is KtNamedFunction -> source.bodyExpression
            is KtProperty -> source.getter?.bodyExpression
            else -> null
        } ?: return false
        inspected(target)
        if (!visiting.add(target)) return cycle
        return try { test(body) } finally { visiting.remove(target) }
    }

    private fun dependency(target: Span?): Boolean {
        if (target == null) return false
        if (target in locals) return true
        // Native notifier getters can read KValue fields, including in helpers.
        if (target.path.startsWith("bindings/") && target.path != DSL_HEADER && target in properties) return true
        val field = properties[target]
        val delegate = field?.delegate?.type
        if (delegate != null) {
            return delegate.propertyReferenceType() != null || (delegate as? ClassType)?.classifier?.key in
                setOf("kflutter.StateValue", "kflutter.ObservableValue", "kflutter.ComputedValue", "kflutter.ObservedValue")
        }
        // Follow transparent Kotlin getters and helpers across files. A
        // recursive edge is conservative; KAuto discards empty captures.
        return inspect(target, cycle = true, test = ::reads)
    }

    fun canBind(node: KtExpression) = reads(node) && !writes(node)

    private fun writes(node: PsiElement): Boolean = when (node) {
        is KtLambdaExpression -> false
        is KtPostfixExpression -> true
        is KtPrefixExpression -> node.operationReference.text in setOf("++", "--") || node.children.any(::writes)
        is KtBinaryExpression -> node.operationReference.text in setOf("=", "+=", "-=") || node.children.any(::writes)
        is KtNameReferenceExpression -> inspect(out.target(node), test = ::writes)
        else -> node.children.any(::writes)
    }

    private fun reads(node: PsiElement): Boolean = when (node) {
        is KtLambdaExpression -> false
        is KtCallableReferenceExpression -> node.receiverExpression?.let(::reads) == true
        is KtCallExpression -> out.target(node) in callbackOrigins || node.children.any(::reads)
        is KtNameReferenceExpression -> dependency(out.target(node))
        is KtQualifiedExpression -> {
            val id = access[out.span(node as KtExpression)]?.callable
            id == "kotlin.reflect.KProperty0.get" || id == "kotlin.reflect.KMutableProperty0.get" ||
                node.children.any(::reads)
        }
        else -> node.children.any(::reads)
    }

    /** Keep writes, unknown calls and captures in event lambdas in their original scope. */
    private fun simple(node: PsiElement): Boolean = when (node) {
        is KtCallExpression -> inspect(out.target(node)) { it !is KtBlockExpression && simple(it) } &&
            node.valueArguments.all { it.getArgumentExpression()?.let(::simple) == true }
        is KtLambdaExpression, is KtPostfixExpression, is KtCallableReferenceExpression -> false
        is KtBinaryExpression -> node.operationReference.text !in setOf("=", "+=", "-=") && node.children.all(::simple)
        is KtPrefixExpression -> node.operationReference.text !in setOf("++", "--") && node.children.all(::simple)
        else -> node.children.all(::simple)
    }

    fun track(node: KtProperty, isContent: (KtLambdaExpression) -> Boolean): String? {
        val value = node.initializer ?: return null
        val span = out.span(node)
        if (node.isVar || node.hasDelegate() || !canBind(value)) return null
        if (!simple(value) && !out.isWidget(properties[span]?.type)) return null
        val uses = usages[span].orEmpty()
        if (uses.isEmpty()) return null
        for (use in uses) {
            var current: PsiElement? = node.containingKtFile.findElementAt(use.start)
            while (current != null && current != node.parent) {
                if (current is KtLambdaExpression && !isContent(current)) return null
                current = current.parent
            }
        }
        val name = "_local${span.start}"
        locals[span] = name
        return name
    }
}
