package dev.evilkt.kdart

import dev.evilkt.kmr.compiler.PropertyInfo
import dev.evilkt.kmr.compiler.Span
import dev.evilkt.kmr.type.*
import org.jetbrains.kotlin.psi.*

/** Property handles work in a plain Dart library too. Only the owner decides how to notify a UI. */
internal class DartProperties(private val out: DartEmitter) {
    private val fields = out.model.properties.associateBy { it.origin }
    private val references = out.model.propertyReferences.associateBy { it.use }
    private var reads = false
    private var writes = false

    fun info(node: KtProperty): PropertyInfo = fields[out.span(node)]
        ?: out.unsupported(node, "missing resolved property")

    fun handle(node: KtElement, type: PropertyReferenceType): String {
        if (type.receivers.isNotEmpty()) out.unsupported(node, "bind the receiver before passing a property reference")
        reads = true
        if (type.writable) writes = true
        val name = if (type.writable) "KMutableProperty0" else "KProperty0"
        return "$name<${out.type(node, type.value)}>"
    }

    fun support() = buildString {
        if (reads) appendLine("""
            class KProperty0<T> {
              final T Function() get;
              const KProperty0(this.get);
            }
        """.trimIndent())
        if (writes) appendLine("""
            class KMutableProperty0<T> extends KProperty0<T> {
              final void Function(T) set;
              const KMutableProperty0(super.get, this.set);
            }
        """.trimIndent())
    }

    fun reference(node: KtCallableReferenceExpression): String {
        val ref = references[out.span(node)] ?: out.unsupported(node, "expected a resolved property reference")
        val type = handle(node, ref.type)
        val name = out.identifier(node, ref.name)
        fun bind(access: String): String {
            val setter = if (ref.type.writable) ", (_next) => $access = _next" else ""
            return "$type(() => $access$setter)"
        }
        val receiver = node.receiverExpression
        if (receiver != null && receiver !is KtThisExpression) {
            // Evaluate even an effectful receiver exactly once, at reference creation.
            return "(() { final _receiver = ${out.expr(receiver)}; return ${bind("_receiver.$name")}; })()"
        }
        val top = ref.target?.let(out::symbol)
        return bind(top ?: "this.$name")
    }

    /** A delegated alias forwards to the current configuration, including after didUpdateWidget. */
    fun accessors(node: KtProperty, name: String, field: PropertyInfo): String {
        val type = out.type(node, field.type)
        val delegate = field.delegate
        if (delegate == null) {
            val getter = node.getter?.takeUnless { it.hasBlockBody() }?.bodyExpression
            if (getter == null || !field.explicitGetter || node.isVar || node.initializer != null) {
                out.unsupported(node, "expected val with an expression getter")
            }
            return "$type get $name => ${out.expr(getter)};"
        }
        val ref = delegate.type.propertyReferenceType()
        if (ref == null || ref.receivers.isNotEmpty() || delegate.provideDelegate != null ||
            delegate.getValue?.callable != "kotlin.getValue" ||
            field.mutable && (!ref.writable || delegate.setValue?.callable != "kotlin.setValue")) {
            out.unsupported(node, "expected a bound Kotlin property delegate")
        }
        val expression = node.delegateExpression!!
        if (expression !is KtNameReferenceExpression && expression !is KtCallableReferenceExpression) {
            out.unsupported(expression, "pass a stable property handle as the delegate")
        }
        if (expression is KtCallableReferenceExpression && expression.receiverExpression != null &&
            expression.receiverExpression !is KtThisExpression) {
            out.unsupported(expression, "pass the bound reference as a parameter")
        }
        val source = out.expr(expression)
        val setter = if (field.mutable) "\nset $name($type _next) => $source.set(_next);" else ""
        return "$type get $name => $source.get();$setter"
    }

    fun topLevel(node: KtProperty): String {
        val field = info(node)
        val name = requireNotNull(out.symbol(field.origin))
        if (node.hasDelegate() || node.accessors.isNotEmpty()) return accessors(node, name, field)
        val value = node.initializer ?: out.unsupported(node, "property needs an initializer")
        val type = out.type(node, field.type)
        val init = if ((field.type as? ClassType)?.classifier?.key == "kflutter.EnvironmentKey") {
            out.environmentKey(value, type, field.name)
        } else out.expr(value)
        val modifier = if (field.mutable) "" else "final "
        return "$modifier$type $name = $init;"
    }
}
