package dev.evilkt.kdart

import dev.evilkt.kmr.jvm.suppliedArguments
import dev.evilkt.kdart.WidgetParent as Parent

import dev.evilkt.kmr.compiler.Span
import dev.evilkt.kmr.type.ClassDeclaration
import dev.evilkt.kmr.type.KType
import dev.evilkt.kmr.type.SymbolId
import dev.evilkt.kmr.type.ClassType
import dev.evilkt.kmr.type.FunctionDeclaration
import dev.evilkt.kmr.type.KFile
import dev.evilkt.kmr.type.TypeParameter
import org.jetbrains.kotlin.psi.*

/**
 * The compiler sees ordinary receiver lambdas. Only calls bound to Ui.kt are
 * DSL operations. A nested builder constructs its own list of real Widgets.
 */
internal class FlutterDsl(private val out: DartEmitter, factory: KtPsiFactory) {
    private val flutter = "_d_kflutter"
    val views = FlutterViews(out)
    val reads = FlutterReads(out)
    private var automatic = true

    private fun grouped(build: () -> String): String {
        val previous = automatic
        automatic = false
        return try { build() } finally { automatic = previous }
    }

    private fun live(value: KtExpression) = automatic && reads.canBind(value)
    private fun auto(child: String) = "$flutter.KAuto.node(() => $child)"
    private val custom = mutableMapOf<Span, Pair<KtNamedFunction, String>>()
    private val fragments = out.model.files.flatMap { it.declarations }.filterIsInstance<FunctionDeclaration>()
        .filter(::isFragment).mapNotNull { out.model.origins[it.id] }.filterNot { it.path.startsWith("sdk/") }.toSet()

    private val expressions = WidgetExpressions(out, ::operation, out::sdkFunction)

    private fun receiver(fn: FunctionDeclaration) = (fn.extensionReceiver as? ClassType)?.classifier?.key
    fun isFragment(fn: FunctionDeclaration) = receiver(fn) in
        setOf("kflutter.UiScope", "kflutter.FlexScope", "kflutter.StackScope")

    fun isModifier(fn: FunctionDeclaration) = fn.typeParameterCount == 1 &&
        fn.extensionReceiver is TypeParameter && fn.extensionReceiver == fn.result

    fun registerModifier(node: KtNamedFunction, fn: FunctionDeclaration, name: String) {
        if (isModifier(fn)) custom[out.model.origins.getValue(fn.id)] = node to name
    }

    // K2 verifies the generic receiver. Only the resulting Widget crosses the Dart boundary.
    fun modifier(node: KtNamedFunction, name: String, params: String): String {
        val body = node.bodyExpression ?: out.unsupported(node, "expected a modifier chain")
        val (base, calls) = expressions.chain(body)
        val inner = when (base) {
            is KtThisExpression -> "_child"
            is KtCallExpression -> wrap("_child", operation(base) ?: out.unsupported(base, "expected a modifier"))
            else -> out.unsupported(base, "a modifier must decorate its receiver")
        }
        val extra = if (params.isBlank()) "" else ", $params"
        out.flutter()
        return "$flutter.Widget $name($flutter.Widget _child$extra) => ${calls.fold(inner, ::wrap)};"
    }

    fun fragment(node: KtNamedFunction, fn: FunctionDeclaration, name: String, params: String): String {
        val block = node.bodyBlockExpression ?: out.unsupported(node, "UiScope functions need a block body")
        out.flutter()
        val parent = Parent.of(requireNotNull(receiver(fn)))
        return "List<$flutter.Widget> $name($params) => ${children(block.statements, parent)};"
    }

    private val declarations = buildMap<Int, KtNamedFunction> {
        val header = flutterHeader(out.analysis.input)
        val file = factory.createFile("Ui.kt", header)
        fun collect(container: KtDeclarationContainer) {
            for (declaration in container.declarations) {
                if (declaration is KtNamedFunction) put(declaration.textRange.startOffset, declaration)
                if (declaration is KtClass) collect(declaration)
            }
        }
        collect(file)
    }

    fun registerView(node: KtClass, file: KFile) = views.register(node, file)
    fun emitViews(include: (KtClass) -> Boolean): List<String> = views.emit(::operation, include)

    private fun operation(site: KtCallExpression): WidgetOp? {
        val target = out.target(site) ?: return null
        val user = custom[target]
        val fn = if (target.path == DSL_HEADER) {
            declarations[target.start] ?: out.unsupported(site, "unknown kFlutter signature")
        } else user?.first ?: return null
        val args = site.suppliedArguments(fn)
        return WidgetOp(site, fn, args, user?.second)
    }

    fun environmentKey(value: KtExpression, type: String, name: String): String {
        val op = (value as? KtCallExpression)?.let(::operation)
        if (op?.builtin != "environmentKey") out.unsupported(value, "declare a stable key with environmentKey()")
        val default = op.args["default"] ?: return "$type('$name')"
        return "$type.withDefault('$name', ${out.expr(default)})"
    }

    fun expression(site: KtCallExpression, target: Span?): String? {
        if (target == null) return views.constructor(site)
        if (target.path != DSL_HEADER) return null
        val op = operation(site) ?: return null
        if (op.name == "onDispose") return "_effect.onDispose(${out.expr(op["cleanup"])})"
        if (op.name != "ui") out.unsupported(site, "${op.name} needs a kFlutter builder")
        out.flutter()
        return root(content(op).dropWhile { it in views.registrations })
    }

    private fun content(call: WidgetOp): List<KtExpression> {
        val lambda = call["content"] as? KtLambdaExpression
            ?: out.unsupported(call.site, "expected a literal UiScope block")
        return lambda.bodyExpression!!.statements
    }

    private fun dynamic(child: String) = "$flutter.KDynamic(builder: (_) => $child)"

    private fun deferred(expression: KtExpression): String {
        val lambda = expression as? KtLambdaExpression
            ?: out.unsupported(expression, "use a literal binding lambda")
        val statements = lambda.bodyExpression!!.statements
        return if (statements.size == 1) out.expr(statements.single())
            else "(${out.lambda(lambda, returnsValue = true)})()"
    }

    private fun root(nodes: List<KtExpression>): String = when {
        nodes.isEmpty() -> "$flutter.SizedBox.shrink()"
        nodes.size == 1 && nodes.single() !is KtIfExpression && nodes.single() !is KtProperty &&
            nodes.single() !is KtForExpression && !isFragmentCall(nodes.single()) -> widget(nodes.single(), Parent.PLAIN)
        else -> layout(nodes, Parent.PLAIN) { children ->
            "$flutter.Column(mainAxisSize: $flutter.MainAxisSize.min, children: $children)"
        }
    }

    private fun isFragmentCall(node: KtExpression) = node is KtCallExpression && out.target(node) in fragments

    private fun withLocals(nodes: List<KtExpression>, build: (List<KtExpression>) -> String): String {
        val locals = nodes.takeWhile { it is KtProperty }
        if (locals.isEmpty()) return build(nodes)
        val declarations = locals.joinToString(" ") {
            val slot = if (automatic) reads.track(it as KtProperty, expressions::isContent) else null
            if (slot == null) out.statement(it)
            else "final $slot = _d_kflutter.KLocal(() => ${out.expr((it as KtProperty).initializer!!)});"
        }
        return "(() { $declarations return ${build(nodes.drop(locals.size))}; })()"
    }

    // Variable-arity children must stay direct children of their original Flex
    // or Stack. Preserve widget identity for every unchanged sibling.
    private fun layout(nodes: List<KtExpression>, parent: Parent, reactive: Boolean = false,
                       construct: (String) -> String): String = withLocals(nodes) { entries ->
        val structural = entries.any { (it is KtIfExpression || it is KtForExpression || isFragmentCall(it)) && live(it) }
        if (!structural && !reactive) return@withLocals construct(list(entries, parent))
        val parts = entries.joinToString(", ") { node ->
            when {
                node is KtIfExpression -> {
                    val yes = branchList(node.then!!, parent)
                    val no = node.`else`?.let { branchList(it, parent) } ?: "<$flutter.Widget>[]"
                    "$flutter.KPart.branch(() => ${out.expr(node.condition!!)}, (_active) => _active ? $yes : $no)"
                }
                node is KtForExpression -> "$flutter.KPart.group(() => ${list(listOf(node), parent)})"
                isFragmentCall(node) -> "$flutter.KPart.group(() => ${out.expr(node)})"
                else -> "$flutter.KPart.child(${widget(node, parent)})"
            }
        }
        "$flutter.KAuto.layout(<$flutter.KPart>[$parts], (_children) => ${construct("_children")})"
    }

    private fun branchList(body: KtExpression, parent: Parent): String =
        children(if (body is KtBlockExpression) body.statements else listOf(body), parent)

    private fun children(nodes: List<KtExpression>, parent: Parent) = withLocals(nodes) { list(it, parent) }

    private fun list(nodes: List<KtExpression>, parent: Parent): String {
        val entries = nodes.joinToString(", ") { node ->
            when {
                node is KtForExpression -> {
                    val parameter = node.loopParameter ?: out.unsupported(node, "expected one loop parameter")
                    val name = out.identifier(parameter, parameter.name)
                    val input = node.loopRange ?: out.unsupported(node, "missing collection")
                    val body = node.body ?: out.unsupported(node, "missing loop body")
                    "for (final $name in ${out.expr(input)}) ...${branchList(body, parent)}"
                }
                node is KtIfExpression -> condition(node, parent)
                isFragmentCall(node) -> "...${out.expr(node)}"
                else -> widget(node, parent)
            }
        }
        return "<$flutter.Widget>[$entries]"
    }

    private fun condition(node: KtIfExpression, parent: Parent): String {
        fun branch(body: KtExpression): String = when (body) {
            is KtBlockExpression -> "...${children(body.statements, parent)}"
            is KtIfExpression -> condition(body, parent)
            else -> if (isFragmentCall(body)) "...${out.expr(body)}" else widget(body, parent)
        }
        val positive = branch(node.then!!)
        val negative = node.`else`?.let { " else ${branch(it)}" }.orEmpty()
        return "if (${out.expr(node.condition!!)}) $positive$negative"
    }

    private fun widget(expression: KtExpression, parent: Parent, isolateRoot: Boolean = true): String {
        val (site, op, modifiers) = expressions.node(expression, parent)
        if (op == null) {
            val child = when (site) {
                is KtIfExpression -> "(${out.expr(site.condition!!)} ? ${singleBranch(site.then!!, parent)} : ${singleBranch(site.`else` ?: out.unsupported(site, "missing else"), parent)})"
                is KtWhenExpression -> out.whenValue(site) { singleBranch(it, parent) }
                else -> out.expr(site)
            }
            return modifiers.fold(if (isolateRoot && live(site)) auto(child) else child, ::wrapSite)
        }

        // Text and button attributes belong to their leaf. Layout wraps the leaf
        // in source order, so padding().background() differs from the inverse.
        var boundLabel = op.name == "Text" && "content" in op.args
        val style = linkedMapOf<String, String>()
        var lines: String? = null
        var textStyle = op.args["style"]?.let(out::expr)
        fun flushTextStyle() {
            if (style.isEmpty()) return
            val fields = style.entries.joinToString { "${it.key}: ${it.value}" }
            textStyle = textStyle?.let { "$flutter.TextStyle().merge($it).copyWith($fields)" }
                ?: "$flutter.TextStyle($fields)"
            style.clear()
        }
        var buttonStyle: String? = null
        val wrappers = mutableListOf<WidgetOp>()
        for (mod in modifiers) {
            when (mod.builtin) {
                "singleLine" -> lines = "1"
                "maxLines" -> lines = out.expr(mod["lines"])
                "textStyle" -> {
                    flushTextStyle()
                    val next = out.expr(mod["style"])
                    textStyle = textStyle?.let { "$flutter.TextStyle().merge($it).merge($next)" } ?: next
                }
                "bold" -> style["fontWeight"] = "$flutter.FontWeight.bold"
                "fontWeight" -> style["fontWeight"] = out.expr(mod["weight"])
                "fontSize" -> style["fontSize"] = pixels(mod["size"])
                "fontFamily" -> style["fontFamily"] = out.expr(mod["name"])
                "lineHeight" -> style["height"] = out.expr(mod["factor"])
                "foregroundColor" -> {
                    val read = mod.args["read"]
                    if (read != null) boundLabel = true
                    style["color"] = if (read != null) deferred(read) else out.expr(mod["color"])
                }
                "buttonStyle" -> buttonStyle = out.expr(mod["style"])
                else -> wrappers += mod
            }
        }
        val leaf = when (op.name) {
            "Spacer" -> "$flutter.Spacer(flex: ${flex(op)})"
            "Dynamic" -> dynamic(grouped { root(content(op)) })
            "watch", "effect" -> out.unsupported(site, "register watch or effect in init or at the start of ui")
            "Themed" -> {
                val lambda = op["content"] as? KtLambdaExpression
                    ?: out.unsupported(site, "expected a Themed block")
                val name = lambda.valueParameters.singleOrNull()?.let { out.identifier(it, it.name) } ?: "it"
                "$flutter.KDynamic(builder: (_ctx) { final $name = $flutter.Theme.of(_ctx); return ${root(content(op))}; })"
            }
            "Icon" -> "$flutter.Icon(${out.expr(op["symbol"])}" +
                optional(op, "size", ::pixels) + optional(op, "color") + ")"
            "Text" -> {
                flushTextStyle()
                val suffix = textStyle?.let { ", style: $it" }.orEmpty()
                val value = op.args["content"]?.let(::deferred) ?: out.expr(op["value"])
                val overflow = lines?.let { ", maxLines: $it, overflow: $flutter.TextOverflow.ellipsis" }.orEmpty()
                val text = "$flutter.Text($value$suffix$overflow)"
                if (boundLabel) dynamic(text) else text
            }
            "Toggle", "TextField" -> {
                val label = out.expr(op["label"])
                val binding = out.expr(op["value"])
                val arguments = "value: _binding.get(), onChanged: _binding.set"
                val widget = if (op.name == "Toggle")
                    "$flutter.Material(type: $flutter.MaterialType.transparency, " +
                        "child: $flutter.SwitchListTile(title: $flutter.Text($label), $arguments))"
                else "$flutter.KBoundTextField(label: $label, $arguments)"
                "$flutter.KDynamic(builder: (_) { final _binding = $binding; return $widget; })"
            }
            "Button" -> {
                val child = op.args["label"]?.let { "$flutter.Text(${out.expr(it)})" } ?: root(content(op))
                val suffix = buttonStyle?.let { ", style: $it" }.orEmpty()
                "$flutter.FilledButton(onPressed: ${out.expr(op["action"])}, child: $child$suffix)"
            }
            "LazyColumn", "LazyGrid" -> {
                val lambda = op["content"] as? KtLambdaExpression ?: out.unsupported(site, "use a literal item builder")
                val name = lambda.valueParameters.singleOrNull()?.let { out.identifier(it, it.name) } ?: "it"
                val count = out.expr(op["count"])
                val spacing = op.args["spacing"]?.let(::pixels) ?: "0.0"
                val child = root(content(op))
                val sizing = op.args["shrinkWrap"]?.let {
                    val wrap = out.expr(it)
                    val locked = "const $flutter.NeverScrollableScrollPhysics()"
                    val physics = when (wrap) {
                        "true" -> locked
                        "false" -> "null"
                        else -> "$wrap ? $locked : null"
                    }
                    "shrinkWrap: $wrap, primary: false, physics: $physics, "
                }.orEmpty()
                val build = "${sizing}padding: $flutter.EdgeInsets.zero, itemCount: $count, itemBuilder: (_, $name) => ${dynamic(child)}"
                if (op.name == "LazyGrid") {
                    val delegate = "$flutter.SliverGridDelegateWithFixedCrossAxisCount(crossAxisCount: ${out.expr(op["columns"])}, " +
                        "mainAxisExtent: ${out.expr(op["extent"])}, crossAxisSpacing: $spacing, mainAxisSpacing: $spacing)"
                    "$flutter.GridView.builder(gridDelegate: $delegate, $build)"
                } else "$flutter.ListView.separated(separatorBuilder: (_, _) => $flutter.SizedBox(height: $spacing), $build)"
            }
            else -> op.layout<String>(
                children = { scope, create -> layout(content(op), scope, live(site), create) },
                value = out::expr, pixels = ::pixels, constant = { "$flutter.$it" },
                construct = { name, args ->
                    args.entries.joinToString(", ", "$flutter.$name(", ")") { (k, v) -> "$k: $v" }
                }) ?: out.unsupported(site, "expected a kFlutter child, found ${op.name}")
        }
        val local = op.name in setOf("Text", "Icon", "Button", "Spacer", "LazyGrid", "LazyColumn") && !boundLabel &&
            (live(site) || modifiers.any { it !in wrappers && live(it.site) })
        return wrappers.fold(if (local) auto(leaf) else leaf, ::wrapSite)
    }

    private fun wrapSite(child: String, modifier: WidgetOp): String {
        if (!live(modifier.site)) return wrap(child, modifier)
        return "$flutter.KAuto.decorate($child, (_child) => ${wrap("_child", modifier)})"
    }

    private fun optional(call: WidgetOp, key: String, emit: (KtExpression) -> String = out::expr): String =
        call.args[key]?.let { ", $key: ${emit(it)}" }.orEmpty()

    private fun pixels(value: KtExpression): String = "(${out.expr(value)}).toDouble()"

    private fun slotBody(block: KtLambdaExpression, general: Boolean) =
        withLocals(block.bodyExpression!!.statements) { nodes ->
            val value = nodes.singleOrNull() ?: out.unsupported(block, "content expects exactly one Widget")
            if (!general) expressions.requireUnwrapped(value)
            widget(value, Parent.PLAIN, general)
        }

    fun compose(call: ContentInvocation, constructor: String): String {
        out.flutter()
        return call.render(
            value = out::expr,
            single = { block, slot -> slotBody(block, slot.element == "kflutter.Element") },
            collection = { block, parent, build ->
                val entries = block.bodyExpression!!.statements
                if (expressions.restricted(call.site)) build(children(entries, parent))
                else layout(entries, parent, live(call.site), build)
            },
            builder = { block, slot ->
                val params = call.parameters(out, block, slot.parameters.size)
                val value = slotBody(block, slot.element == "kflutter.Element")
                params.joinToString(", ", "(", ") => $value")
            },
            construct = { args ->
                args.joinToString(", ", "$constructor(", ")") { (label, value) ->
                    if (label == null) value else "$label: $value"
                }
            })
    }

    private fun singleBranch(expr: KtExpression, parent: Parent): String {
        if (expr !is KtBlockExpression) return widget(expr, parent, false)
        return withLocals(expr.statements) { widget(it.singleOrNull() ?: out.unsupported(expr, "expected one Widget"), parent, false) }
    }

    private fun flex(op: WidgetOp): String {
        val value = op.args["flex"] ?: return "1"
        val constant = value.text.replace("_", "").toIntOrNull()
        if (constant != null && (constant < 0 || op.name == "Spacer" && constant == 0)) {
            out.unsupported(value, "invalid flex for ${op.name}")
        }
        return out.expr(value)
    }

    private fun position(child: String, op: WidgetOp): String {
        for (axis in listOf(listOf("left", "right", "width"), listOf("top", "bottom", "height"))) {
            if (op.args.keys.containsAll(axis)) {
                out.unsupported(op.site, "Positioned accepts at most two of ${axis.joinToString()}")
            }
        }
        val coordinates = op.args.map { (key, value) -> "$key: ${pixels(value)}, " }.joinToString("")
        return "$flutter.Positioned(${coordinates}child: $child)"
    }

    private fun wrap(child: String, modifier: WidgetOp): String = when (modifier.builtin) {
        null -> {
            if (modifier.site.valueArguments.any { it.isNamed() }) {
                out.unsupported(modifier.site, "use positional arguments on custom modifiers")
            }
            val args = listOf(child) + modifier.args.values.map(out::expr)
            "${modifier.customName}(${args.joinToString()})"
        }
        "padding" -> {
            val insets = modifier.args["all"]?.let { "all(${pixels(it)})" } ?:
                "symmetric(horizontal: ${pixels(modifier["horizontal"])}, vertical: ${pixels(modifier["vertical"])})"
            "$flutter.Padding(padding: $flutter.EdgeInsets.$insets, child: $child)"
        }
        "background" -> "$flutter.ColoredBox(color: ${out.expr(modifier["color"])}, child: $child)"
        "cornerRadius" -> "$flutter.ClipRRect(borderRadius: $flutter.BorderRadius.circular(${pixels(modifier["radius"])}), child: $child)"
        "fillWidth" -> "$flutter.SizedBox(width: double.infinity, child: $child)"
        "fillHeight" -> "$flutter.SizedBox(height: double.infinity, child: $child)"
        "opacity" -> "$flutter.Opacity(opacity: ${out.expr(modifier["value"])}, child: $child)"
        "frame" -> "$flutter.SizedBox(child: $child${optional(modifier, "width", ::pixels)}${optional(modifier, "height", ::pixels)})"
        "centered" -> "$flutter.Center(child: $child)"
        "expanded" -> "$flutter.Expanded(flex: ${flex(modifier)}, child: $child)"
        "flexible" -> "$flutter.Flexible(flex: ${flex(modifier)}${optional(modifier, "fit")}, child: $child)"
        "positioned" -> position(child, modifier)
        "positionedFill" -> "$flutter.Positioned.fill(child: $child)"
        "decoration" -> "$flutter.DecoratedBox(decoration: ${out.expr(modifier["decoration"])}, child: $child)"
        "environment" -> "${out.expr(modifier["key"])}.provide(${out.expr(modifier["value"])}, $child)"
        "theme" -> "$flutter.Theme(data: ${out.expr(modifier["data"])}, child: $child)"
        "defaultTextStyle" -> "$flutter.DefaultTextStyle.merge(style: ${out.expr(modifier["style"])}, child: $child)"
        "iconTheme" -> "$flutter.IconTheme.merge(data: ${out.expr(modifier["data"])}, child: $child)"
        "filledButtonTheme" -> "$flutter.FilledButtonTheme(data: $flutter.FilledButtonThemeData(style: ${out.expr(modifier["style"])}), child: $child)"
        "onTap" -> "$flutter.GestureDetector(onTap: ${out.expr(modifier["action"])}, child: $child)"
        "id" -> "$flutter.KeyedSubtree(key: $flutter.ValueKey(${out.expr(modifier["key"])}), child: $child)"
        else -> out.unsupported(modifier.site, "unknown modifier ${modifier.name}")
    }
}
