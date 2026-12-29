package dev.evilkt.kdart

import dev.evilkt.kmr.compiler.Span
import dev.evilkt.kmr.type.*
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.*

private typealias Operation = (KtCallExpression) -> WidgetOp?

/** A View owns its resources per mounted State. Observable has its own Dart lifetime. */
internal class FlutterViews(private val out: DartEmitter) {
    private val flutter = "_d_kflutter"
    private data class View(val node: KtClass, val declaration: ClassDeclaration, val name: String, val model: Boolean)
    private val views = mutableMapOf<String, View>()
    private val methods = mutableSetOf<Span>()
    val registrations = mutableSetOf<KtExpression>()

    fun register(node: KtClass, file: KFile) {
        val name = out.identifier(node, node.name)
        val declaration = file.declarations.filterIsInstance<ClassDeclaration>().single { it.name == name }
        val parent = (declaration.supertypes.singleOrNull() as? ClassType)?.classifier?.key
        if (parent !in setOf("kflutter.View", "kflutter.Observable") || node.typeParameters.isNotEmpty() ||
            node.isInterface() || node.hasModifier(KtTokens.ABSTRACT_KEYWORD)) {
            out.unsupported(node, "expected a concrete kflutter.View or Observable")
        }
        val exported = file.exports.any { it.declaration.id == declaration.id }
        val view = View(node, declaration, if (exported) name else "_$name", parent == "kflutter.Observable")
        if (views.put(name, view) != null) out.unsupported(node, "duplicate class $name")
        if (view.model) declaration.declarations.filterIsInstance<FunctionDeclaration>()
            .mapNotNullTo(methods) { out.model.origins[it.id] }
        out.flutter()
    }

    fun isMethod(target: Span?) = target in methods
    fun typeName(id: SymbolId): String? =
        views.values.singleOrNull { it.declaration.id == id }?.also { out.useDeclaration(it.node) }?.name

    fun constructor(call: KtCallExpression): String? {
        val callee = call.calleeExpression as? KtNameReferenceExpression ?: return null
        val view = views[callee.getReferencedName()] ?: return null
        out.useDeclaration(view.node)
        if (call.valueArguments.any { it.isNamed() }) out.unsupported(call, "use positional constructor arguments")
        val args = call.valueArguments.joinToString { out.expr(it.getArgumentExpression()!!) }
        return "${view.name}($args)"
    }

    fun emit(resolve: Operation, include: (KtClass) -> Boolean) = views.values.filter { include(it.node) }.map { view ->
        out.flutter()
        val props = view.node.primaryConstructorParameters.associate { param ->
            val name = out.identifier(param, param.name)
            val property = view.declaration.declarations.filterIsInstance<PropertyDeclaration>()
                .singleOrNull { it.name == name }
            if (property == null || param.isMutable || !param.hasValOrVar() || param.hasDefaultValue()) {
                out.unsupported(param, "expected a public val parameter without a default")
            }
            name to out.type(param, property.result)
        }
        val callbacks = view.declaration.declarations.filterIsInstance<PropertyDeclaration>()
            .filter { it.name in props && (it.result as? ClassType)?.classifier?.key?.startsWith("kotlin.Function") == true }
            .associate { out.model.origins.getValue(it.id) to it.name }
        out.withCallbacks(callbacks) {
            val members = view.node.declarations.filterIsInstance<KtProperty>().map { member(it, resolve, view.model) }
            if (view.model) emitModel(view, props, members) else emitView(view, props, members, resolve)
        }
    }

    private fun emitModel(view: View, props: Map<String, String>, members: List<Member>) = buildString {
        appendLine("class ${view.name} extends $flutter.KObservable {")
        for ((name, type) in props) appendLine("final $type $name;")
        appendLine("${view.name}(${props.keys.joinToString { "this.$it" }}) {")
        for (member in members) member.initialize?.let { appendLine(it) }
        appendLine("}")
        for (member in members) appendLine(member.code)
        for (node in view.node.declarations) {
            if (node is KtProperty) continue
            if (node !is KtNamedFunction || node.hasModifier(KtTokens.SUSPEND_KEYWORD) ||
                node.typeParameters.isNotEmpty() || node.receiverTypeReference != null) {
                out.unsupported(node, "expected a synchronous Observable method")
            }
            val fn = view.declaration.declarations.filterIsInstance<FunctionDeclaration>()
                .singleOrNull { it.name == node.name } ?: out.unsupported(node, "expected one public method per name")
            val args = node.valueParameters.zip(fn.parameters).joinToString { (arg, type) ->
                if (arg.hasDefaultValue() || arg.isVarArg) out.unsupported(arg, "use required parameters")
                "${out.type(arg, type)} ${out.identifier(arg, arg.name)}"
            }
            val body = node.bodyExpression ?: out.unsupported(node, "expected method body")
            append("${out.type(node, fn.result)} ${out.identifier(node, node.name)}($args)")
            if (body is KtBlockExpression) appendLine(" { ${body.statements.joinToString(" ") { out.statement(it) }} }")
            else appendLine(" => ${out.expr(body)};")
        }
        append("}")
    }

    private fun emitView(view: View, props: Map<String, String>, members: List<Member>, resolve: Operation): String {
        val node = view.node
        val body = node.declarations.filterIsInstance<KtNamedFunction>().singleOrNull()
        if (body == null || body.name != "body" || !body.hasModifier(KtTokens.OVERRIDE_KEYWORD) || body.hasBlockBody()) {
            out.unsupported(node, "expected override fun body() = ui { ... }")
        }
        val initializers = members.mapNotNull { it.initialize }.toMutableList()
        val setup = node.declarations.filterIsInstance<KtClassInitializer>()
        if (members.size + setup.size + 1 != node.declarations.size) out.unsupported(node, "unsupported View member")
        val hooks = setup.flatMap { (it.body as KtBlockExpression).statements }.toMutableList()
        val ui = (body.bodyExpression as? KtCallExpression)?.let(resolve)
        if (ui?.builtin == "ui") {
            val statements = (ui["content"] as? KtLambdaExpression)?.bodyExpression?.statements.orEmpty()
            val prefix = statements.takeWhile {
                (it as? KtCallExpression)?.let(resolve)?.builtin in setOf("watch", "effect")
            }
            registrations.addAll(prefix)
            hooks.addAll(prefix)
        }
        for (hook in hooks) initializers += reaction(hook, resolve)
        val updates = members.mapNotNull { it.update }
        val inherited = members.any { it.needsContext }
        val stateful = initializers.isNotEmpty() || inherited
        val reactive = initializers.isNotEmpty()
        val stateName = "_${view.name.removePrefix("_")}State"
        val parent = if (stateful) "StatefulWidget" else "StatelessWidget"
        return buildString {
            appendLine("class ${view.name} extends $flutter.$parent {")
            for ((name, type) in props) appendLine("final $type $name;")
            val params = props.keys.joinToString { "this.$it" }
            appendLine("${view.name}($params);")
            if (stateful) {
                appendLine("@override $flutter.State<${view.name}> createState() => $stateName();")
                appendLine("}")
                appendLine("class $stateName extends $flutter.State<${view.name}> {")
                for ((name, type) in props) appendLine("$type get $name => widget.$name;")
            }
            if (reactive) {
                appendLine("late final _signals = $flutter.KSignals(() { if (mounted) setState(() {}); });")
                if (inherited) {
                    appendLine("bool _initialized = false;")
                    appendLine("@override void didChangeDependencies() {")
                    appendLine("super.didChangeDependencies();")
                    appendLine("if (_initialized) { _signals.inputsChanged(); return; }")
                    appendLine("_initialized = true;")
                } else {
                    appendLine("@override void initState() {")
                    appendLine("super.initState();")
                }
                initializers.forEach { appendLine(it) }
                appendLine("}")
                if (props.isNotEmpty()) {
                    appendLine("@override void didUpdateWidget(covariant ${view.name} oldWidget) {")
                    appendLine("super.didUpdateWidget(oldWidget);")
                    val changed = props.keys.joinToString(" || ") { "!identical(oldWidget.$it, widget.$it)" }
                    appendLine("if ($changed) _signals.inputsChanged();")
                    appendLine("}")
                }
                appendLine("@override void dispose() { _signals.dispose(); super.dispose(); }")
            }
            for (member in members) appendLine(member.code)
            val render = out.expr(body.bodyExpression!!)
            val sync = if (updates.isEmpty()) "null" else "() { ${updates.joinToString(" ")} }"
            val bound = view.declaration.declarations.filterIsInstance<PropertyDeclaration>().any { prop ->
                val classifier = (prop.result as? ClassType)?.classifier
                prop.name in props && (prop.result.propertyReferenceType() != null ||
                    views.values.any { it.model && it.declaration.id == classifier })
            }
            val result = when {
                reactive -> "_signals.build($sync, () => $render)"
                // A stateless child can read a bound property or a model field
                // without its parent reading it during construction.
                bound -> "$flutter.KDynamic(builder: (_) => $render)"
                else -> render
            }
            appendLine("@override $flutter.Widget build($flutter.BuildContext context) => $result;")
            append("}")
        }
    }

    private fun reaction(node: KtExpression, resolve: Operation): String {
        val call = (node as? KtCallExpression)?.let(resolve)
        if (call == null || call.builtin !in setOf("watch", "effect")) {
            out.unsupported(node, "register watch or effect in init or at the start of ui")
        }
        val ref = call.fn.valueParameters.first().typeReference?.text?.startsWith("KProperty0") == true
        fun source(value: KtExpression): String =
            if (ref) "() => (${out.expr(value)}).get()" else "() => ${out.expr(value)}"
        if (call.name == "watch") {
            val input = call["source"]
            val read = if (ref) source(input) else if (input is KtLambdaExpression)
                out.lambda(input, returnsValue = true) else out.expr(input)
            val immediate = call.args["immediate"]?.let { ", immediate: ${out.expr(it)}" }.orEmpty()
            return "_signals.watch($read, ${out.expr(call["change"])}$immediate);"
        }
        val key = call.args["key"]?.let(::source) ?: "null"
        val lambda = call["body"] as? KtLambdaExpression ?: out.unsupported(node, "use a literal effect body")
        return "_signals.effect($key, ${out.lambda(lambda, receiver = "_effect")});"
    }

    private data class Member(val code: String, val initialize: String? = null,
                              val update: String? = null, val needsContext: Boolean = false)

    private fun member(field: KtProperty, resolve: Operation, model: Boolean): Member {
        val name = out.identifier(field, field.name)
        val info = out.properties.info(field)
        val delegate = info.delegate
        if (delegate == null || delegate.type.propertyReferenceType() != null) {
            return Member(out.properties.accessors(field, name, info))
        }
        val type = out.type(field, info.type)
        val call = (field.delegateExpression as? KtCallExpression)?.let(resolve)
        val operator = delegate.getValue
        if (operator?.target?.path != DSL_HEADER || call == null || delegate.provideDelegate != null) {
            out.unsupported(field, "unsupported delegate, expected a kFlutter property")
        }
        val signals = if (model) "kSignals" else "_signals"
        val slot = "_value_$name"
        when (call.builtin) {
            "environment" -> {
                val read = when (call.fn.valueParameters.single().typeReference?.text) {
                    "Theme" -> "$flutter.Theme.of(context)"
                    "CurrentLocale" -> "$flutter.Localizations.localeOf(context)"
                    "MediaQuery" -> "$flutter.MediaQuery.of(context)"
                    else -> "${out.expr(call["key"])}.read(context)"
                }
                return Member("$type get $name => $read;", needsContext = true)
            }
            "computed" -> {
                val lambda = call["read"] as? KtLambdaExpression ?: out.unsupported(field, "expected computed { ... }")
                val read = out.lambda(lambda, returnsValue = true)
                return Member("late final $flutter.KComputed<$type> $slot;\n$type get $name => $slot.value;",
                    "$slot = $signals.computed<$type>($read);")
            }
            "observed" -> {
                val unwrap = call.fn.valueParameters.single().typeReference?.text?.startsWith("ValueListenable") == true
                val sourceType = if (unwrap) "$flutter.ValueListenable<$type>" else type
                val read = if (unwrap) "$slot.current.value" else "$slot.current"
                val code = "late final $flutter.KSource<$sourceType> $slot;\n$type get $name => $read;"
                val factory = call.args["create"]
                if (factory != null) {
                    val create = if (factory is KtLambdaExpression) out.lambda(factory, returnsValue = true)
                        else out.expr(factory)
                    return Member(code, "$slot = $signals.own<$type>($create);")
                }
                val source = call["source"]
                if (source is KtCallExpression && constructor(source) != null) {
                    out.unsupported(source, "use observed { Model() } to own an instance")
                }
                val input = out.expr(source)
                return Member(code, "$slot = $signals.select<$sourceType>(() => $input);", "$slot.refresh();")
            }
            "state", "observable" -> {
                if (!info.mutable || delegate.setValue?.target?.path != DSL_HEADER) {
                    out.unsupported(field, "expected a var delegated to ${call.name}")
                }
                val initial = out.expr(call["initial"])
                val condition = if (model) "" else "if (mounted && !_signals.disposed) "
                return Member("""
                    late final $flutter.KValue<$type> $slot;
                    $type get $name => $slot.value;
                    set $name($type next) { $condition$slot.value = next; }
                """.trimIndent(), "$slot = $signals.cell<$type>($initial);")
            }
            else -> out.unsupported(field, "unsupported property delegate ${call.name}")
        }
    }
}
