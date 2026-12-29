package dev.evilkt.kdart

import dev.evilkt.kmr.jvm.suppliedArguments
import dev.evilkt.kdart.WidgetParent as Parent

import dev.evilkt.kmr.type.*
import org.jetbrains.kotlin.psi.*

/** Expand the resolved DSL into native calls, lists and explicitly typed closures. */
internal class KernelUi(val ir: KernelEmitter) {
    val reads = FlutterReads(ir, ir::inspectBody)
    private val e = ir.expressions
    private val graph =
        ir.model.files.flatMap { it.declarations }.filterIsInstance<ClassDeclaration>().associateBy { it.id }
    private val classes = graph.values.associateBy { ir.model.origins[it.id] }
    private val parent = classes.mapValues { (_, d) -> (d.supertypes.singleOrNull() as? ClassType)?.classifier?.key }
    val registrations = mutableSetOf<KtExpression>()
    private val declarations =
        ir.model.files
            .flatMap { it.declarations }
            .filterIsInstance<FunctionDeclaration>()
            .associateBy { ir.model.origins[it.id] }

    private fun scope(fn: FunctionDeclaration?) = (fn?.extensionReceiver as? ClassType)?.classifier?.key

    private val scopes = setOf("kflutter.UiScope", "kflutter.FlexScope", "kflutter.StackScope")

    private fun modifier(fn: FunctionDeclaration?) =
        fn != null &&
            fn.typeParameterCount == 1 &&
            fn.extensionReceiver is TypeParameter &&
            fn.extensionReceiver == fn.result

    private var automatic = true

    fun live(value: KtExpression) = automatic && reads.canBind(value)

    private val expressions = WidgetExpressions(ir, ::operation) { ir.declaration(it) as? KtNamedFunction }

    fun local(node: KtNameReferenceExpression): IrNode? {
        val slot = reads.localSlot(node) ?: return null
        return with(KernelBuilder(ir, node)) { read("value", read(slot)) }
    }

    fun operation(site: KtCallExpression): WidgetOp? {
        val ref = ir.origin(site) ?: return null
        val custom = ref.path != DSL_HEADER && modifier(declarations[ref])
        if (ref.path != DSL_HEADER && !custom) return null
        val fn =
            ir.declaration(site) as? KtNamedFunction
                ?: ir.fail(site, "missing DSL declaration for ${site.calleeExpression?.text}")
        val args = site.suppliedArguments(fn)
        return WidgetOp(site, fn, args, if (custom) ir.name(fn) else null)
    }

    fun declarations(node: KtDeclaration): List<IrNode>? {
        val site = ir.span(node)
        if (node is KtClass && parent[site] in setOf("kflutter.View", "kflutter.Observable"))
            return KernelViews(this, node, classes.getValue(site), parent[site] == "kflutter.Observable").lower()
        if (node is KtNamedFunction) {
            val target = declarations[site]
            val receiver = scope(target)
            if (receiver in scopes) {
                val context = Parent.of(requireNotNull(receiver))
                val body = node.bodyBlockExpression ?: ir.fail(node, "expected a UI fragment body")
                val params = ir.parameters(node, node.valueParameters, ir.shape(node))
                val b = KernelBuilder(ir, node)
                val value = children(node, body.statements, context)
                return listOf(b.function(ir.name(node), b.widgets, params, listOf(b.ret(value))))
            }
            if (modifier(target)) {
                val b = KernelBuilder(ir, node)
                val expr = node.bodyExpression ?: ir.fail(node, "expected modifier chain")
                val (base, ops) = expressions.chain(expr)
                val child = b.read("_child")
                val inner =
                    when (base) {
                        is KtThisExpression -> child
                        is KtCallExpression -> wrap(child, operation(base) ?: ir.fail(base, "modifier"))
                        else -> ir.fail(base, "modifier base")
                    }
                val params = listOf(b.param("_child", b.widget)) + ir.parameters(node, node.valueParameters, ir.shape(node))
                return listOf(b.function(ir.name(node), b.widget, params, listOf(b.ret(ops.fold(inner, ::wrap)))))
            }
        }
        if (node is KtProperty && node.initializer is KtCallExpression) {
            val op = operation(node.initializer as KtCallExpression)
            if (op?.name == "environmentKey") {
                val b = KernelBuilder(ir, node)
                val t = ir.type(node, ir.field(node)!!.type)
                val args = listOfNotNull(b.str(ir.name(node)), op.args["default"]?.let(e::value))
                val target = if (args.size == 1) "KEnvironmentKey" else "KEnvironmentKey.withDefault"
                return listOf(
                    b.op(
                        "property",
                        "name" to ir.name(node),
                        "offset" to node.textOffset,
                        "type" to t,
                        "value" to b.make(target, *args.toTypedArray(), types = t.args)))
            }
        }
        return null
    }

    fun special(site: KtCallExpression): IrNode? {
        if (ir.origin(site)?.path != DSL_HEADER) return null
        val op = operation(site) ?: return null
        val b = KernelBuilder(ir, site)
        return when (op.name) {
            "ui" -> root(op)
            "onDispose" -> b.call(b.read("_effect"), "onDispose", e.value(op["cleanup"]))
            else -> ir.fail(site, "${op.name} needs a kFlutter receiver")
        }
    }

    fun content(call: WidgetOp): List<KtExpression> {
        val inline = call["content"] as? KtLambdaExpression ?: ir.fail(call.site, "expected a UI block")
        return inline.bodyExpression!!.statements.dropWhile { it in registrations }
    }

    private fun root(op: WidgetOp): IrNode {
        val b = KernelBuilder(ir, op.site)
        val nodes = content(op)
        return when {
            nodes.isEmpty() -> b.make("SizedBox.shrink")
            nodes.size == 1 &&
                nodes.single() !is KtIfExpression &&
                nodes.single() !is KtProperty &&
                nodes.single() !is KtForExpression &&
                !fragment(nodes.single()) -> widget(nodes.single(), Parent.PLAIN)
            else ->
                layout(op.site, nodes, Parent.PLAIN, false) { children ->
                    b.make(
                        "Column", named = mapOf("mainAxisSize" to b.constant("MainAxisSize.min"), "children" to children))
                }
        }
    }

    private fun fragment(node: KtExpression) = node is KtCallExpression &&
        ir.origin(node)?.path?.startsWith("sdk/") != true && scope(declarations[ir.origin(node)]) in scopes

    private fun withLocals(items: List<KtExpression>, build: (List<KtExpression>) -> IrNode): IrNode {
        val locals = items.takeWhile { it is KtProperty }
        if (locals.isEmpty()) return build(items)
        val statements =
            locals.map {
                val local = it as KtProperty
                val slot = if (automatic) reads.track(local, expressions::isContent) else null
                if (slot == null) e.statement(local)
                else
                    with(KernelBuilder(ir, local)) {
                        val type = ir.type(local, ir.field(local)!!.type)
                        local(
                            slot,
                            flutter("KLocal", type),
                            make("KLocal", thunk(type, e.value(local.initializer!!)), types = listOf(type)))
                    }
            }
        return ir.node(items.first(), "blockValue", "lines" to statements, "value" to build(items.drop(locals.size)))
    }

    private fun branchItems(body: KtExpression) = (body as? KtBlockExpression)?.statements ?: listOf(body)

    private fun children(site: KtElement, items: List<KtExpression>, parent: Parent): IrNode =
        withLocals(items) { list(site, it, parent) }

    private fun list(site: KtElement, items: List<KtExpression>, parent: Parent): IrNode {
        val b = KernelBuilder(ir, site)
        val content =
            items.map { x ->
                when {
                    x is KtIfExpression -> {
                        val yes = children(x.then!!, branchItems(x.then!!), parent)
                        val no = x.`else`?.let { children(it, branchItems(it), parent) } ?: b.list(b.widget, emptyList())
                        b.op("spread", "value" to b.choose(e.value(x.condition!!), yes, no))
                    }
                    x is KtForExpression -> {
                        val param = x.loopParameter ?: ir.fail(x, "single loop parameter")
                        val body = x.body!!
                        b.op(
                            "group",
                            "param" to ir.name(param),
                            "range" to e.value(x.loopRange!!),
                            "value" to children(body, branchItems(body), parent))
                    }
                    fragment(x) -> b.op("spread", "value" to e.value(x))
                    else -> widget(x, parent)
                }
            }
        return b.list(b.widget, content)
    }

    private fun layout(
        site: KtElement,
        items: List<KtExpression>,
        parent: Parent,
        reactive: Boolean,
        construct: (IrNode) -> IrNode
    ): IrNode =
        withLocals(items) { entries ->
            val structural = entries.any { (it is KtIfExpression || it is KtForExpression || fragment(it)) && live(it) }
            if (!reactive && !structural) return@withLocals construct(list(site, entries, parent))
            val b = KernelBuilder(ir, site)
            val parts =
                entries.map { x ->
                    when {
                        x is KtIfExpression -> {
                            val yes = children(x.then!!, branchItems(x.then!!), parent)
                            val no =
                                x.`else`?.let { children(it, branchItems(it), parent) } ?: b.list(b.widget, emptyList())
                            b.make(
                                "KPart.branch",
                                b.thunk(b.bool, e.value(x.condition!!)),
                                b.thunk(b.widgets, b.choose(b.read("_active"), yes, no), "_active" to b.bool))
                        }
                        x is KtForExpression -> b.make("KPart.group", b.thunk(b.widgets, list(x, listOf(x), parent)))
                        fragment(x) -> b.make("KPart.group", b.thunk(b.widgets, e.value(x)))
                        else -> b.make("KPart.child", widget(x, parent))
                    }
                }
            b.make(
                "KAuto.layout",
                b.list(b.flutter("KPart"), parts),
                b.thunk(b.widget, construct(b.read("_children")), "_children" to b.widgets))
        }

    private fun slotBody(block: KtLambdaExpression, general: Boolean) =
        withLocals(block.bodyExpression!!.statements) { nodes ->
            val value = nodes.singleOrNull() ?: ir.fail(block, "content expects exactly one Widget")
            if (!general) expressions.requireUnwrapped(value)
            widget(value, Parent.PLAIN, general)
        }

    fun compose(call: ContentInvocation, target: IrSymbol, types: List<IrType>): IrNode {
        val b = KernelBuilder(ir, call.site)
        return call.render(
            value = e::value,
            single = { block, slot -> slotBody(block, slot.element == "kflutter.Element") },
            collection = { block, parent, build ->
                val entries = block.bodyExpression!!.statements
                if (expressions.restricted(call.site)) build(children(block, entries, parent))
                else layout(block, entries, parent, live(call.site), build)
            },
            builder = { block, slot ->
                val names = call.parameters(ir, block, slot.parameters.size)
                val shape = ir.shape(block) ?: ir.fail(block, "missing builder signature")
                val params = names.zip(shape.parameters.map { ir.type(block, it) })
                val general = slot.element == "kflutter.Element"
                val value = slotBody(block, general)
                b.closure(params, if (general) b.widget else ir.type(block, shape.result), listOf(b.ret(value)))
            },
            construct = { args ->
                b.op("native", "target" to target, "types" to types,
                    "args" to args.map { (label, value) -> b.op("arg", "key" to label, "value" to value) })
            })
    }

    private fun singleBranch(expr: KtExpression, parent: Parent): IrNode =
        withLocals(branchItems(expr)) { widget(it.singleOrNull() ?: ir.fail(expr, "expected one Widget"), parent, false) }

    private fun widget(x: KtExpression, parent: Parent, isolateRoot: Boolean = true): IrNode {
        val (site, op, mods) = expressions.node(x, parent)
        val b = KernelBuilder(ir, site)
        if (op == null) {
            val child = when (site) {
                is KtIfExpression -> b.choose(e.value(site.condition!!), singleBranch(site.then!!, parent),
                    singleBranch(site.`else` ?: ir.fail(site, "missing else"), parent))
                is KtWhenExpression -> e.whenNode(site, true) { singleBranch(it, parent) }
                else -> e.value(site)
            }
            return mods.fold(if (isolateRoot && live(site)) b.auto(child) else child, ::wrapSite)
        }
        var bound = op.name == "Text" && "content" in op.args
        val style = linkedMapOf<String, IrNode>()
        var textStyle = op.args["style"]?.let(e::value)
        var lines: IrNode? = null
        var buttonStyle: IrNode? = null
        val wrappers = mutableListOf<WidgetOp>()
        fun flushStyle() {
            if (style.isEmpty()) return
            textStyle =
                textStyle?.let { b.call(b.call(b.make("TextStyle"), "merge", it), "copyWith", named = style) }
                    ?: b.make("TextStyle", named = style)
            style.clear()
        }
        for (m in mods) {
            when (m.builtin) {
                "singleLine" -> lines = b.int(1)
                "maxLines" -> lines = e.value(m["lines"])
                "bold" -> style["fontWeight"] = b.constant("FontWeight.bold")
                "fontWeight" -> style["fontWeight"] = e.value(m["weight"])
                "fontSize" -> style["fontSize"] = pixels(m["size"])
                "fontFamily" -> style["fontFamily"] = e.value(m["name"])
                "lineHeight" -> style["height"] = e.value(m["factor"])
                "foregroundColor" -> {
                    val read = m.args["read"]
                    if (read != null) bound = true
                    style["color"] = read?.let(::deferred) ?: e.value(m["color"])
                }
                "textStyle" -> {
                    flushStyle()
                    val next = e.value(m["style"])
                    textStyle = textStyle?.let { b.call(b.call(b.make("TextStyle"), "merge", it), "merge", next) } ?: next
                }
                "buttonStyle" -> buttonStyle = e.value(m["style"])
                else -> wrappers += m
            }
        }
        val leaf =
            when (op.name) {
                "Spacer" -> b.make("Spacer", named = mapOf("flex" to flex(op)))
                "Text" -> {
                    flushStyle()
                    val label = op.args["content"]?.let(::deferred) ?: e.value(op["value"])
                    val text =
                        b.make(
                            "Text",
                            label,
                            named =
                                mapOf(
                                    "style" to textStyle,
                                    "maxLines" to lines,
                                    "overflow" to lines?.let { b.constant("TextOverflow.ellipsis") }))
                    if (bound) b.dynamic(text) else text
                }
                "Icon" ->
                    b.make(
                        "Icon",
                        e.value(op["symbol"]),
                        named = mapOf("size" to op.args["size"]?.let(::pixels), "color" to op.args["color"]?.let(e::value)))
                "Button" ->
                    b.make(
                        "FilledButton",
                        named =
                            mapOf(
                                "onPressed" to e.value(op["action"]),
                                "child" to (op.args["label"]?.let { b.make("Text", e.value(it)) } ?: root(op)),
                                "style" to buttonStyle))
                "Dynamic" -> {
                    val previous = automatic
                    automatic = false
                    try {
                        b.dynamic(root(op))
                    } finally {
                        automatic = previous
                    }
                }
                "Themed" -> {
                    val param = (op["content"] as KtLambdaExpression).valueParameters.singleOrNull()?.name ?: "it"
                    val setup = b.local(param, b.flutter("ThemeData"), b.make("Theme.of", b.read("_ctx")))
                    b.make(
                        "KDynamic",
                        named =
                            mapOf(
                                "builder" to
                                    b.closure(listOf("_ctx" to b.context), b.widget, listOf(setup, b.ret(root(op))))))
                }
                "Toggle",
                "TextField" -> input(b, op)
                "LazyColumn",
                "LazyGrid" -> lazyList(b, op)
                else -> op.layout<IrNode>(
                    children = { scope, create -> layout(site, content(op), scope, live(site), create) },
                    value = e::value, pixels = ::pixels, constant = b::constant,
                    construct = { name, args -> b.make(name, named = args) })
                    ?: ir.fail(site, "unexpected kFlutter child ${op.name}")
            }
        val isolate =
            op.name in setOf("Text", "Icon", "Button", "Spacer", "LazyColumn", "LazyGrid") &&
                !bound &&
                (live(site) || mods.any { it !in wrappers && live(it.site) })
        return wrappers.fold(if (isolate) b.auto(leaf) else leaf, ::wrapSite)
    }

    private fun deferred(read: KtExpression): IrNode {
        val lambda = read as? KtLambdaExpression ?: ir.fail(read, "expected a literal lambda")
        val statements = lambda.bodyExpression!!.statements
        return if (statements.size == 1) e.value(statements.single())
        else KernelBuilder(ir, read).call(e.lambda(lambda), "call")
    }

    private fun input(b: KernelBuilder, op: WidgetOp): IrNode =
        with(b) {
            val label = e.value(op["label"])
            val value = e.value(op["value"])
            val t = if (op.name == "Toggle") bool else IrType("kotlin.String")
            val getValue = call(read("_binding"), "get")
            val write = read("set", read("_binding"))
            val child =
                if (op.name == "Toggle")
                    make(
                        "Material",
                        named =
                            mapOf(
                                "type" to constant("MaterialType.transparency"),
                                "child" to
                                    make(
                                        "SwitchListTile",
                                        named =
                                            mapOf(
                                                "title" to make("Text", label),
                                                "value" to getValue,
                                                "onChanged" to write))))
                else make("KBoundTextField", named = mapOf("label" to label, "value" to getValue, "onChanged" to write))
            make(
                "KDynamic",
                named =
                    mapOf(
                        "builder" to
                            closure(
                                listOf("_ctx" to context),
                                widget,
                                listOf(local("_binding", IrType("KMutableProperty0", listOf(t)), value), ret(child)))))
        }

    private fun lazyList(b: KernelBuilder, op: WidgetOp): IrNode =
        with(b) {
            val name = (op["content"] as KtLambdaExpression).valueParameters.singleOrNull()?.name ?: "it"
            val wrap = op.args["shrinkWrap"]?.let(e::value)
            val gap = op.args["spacing"]?.let(::pixels) ?: num(0.0)
            val params =
                mapOf(
                    "padding" to constant("EdgeInsets.zero"),
                    "itemCount" to e.value(op["count"]),
                    "shrinkWrap" to wrap,
                    "primary" to wrap?.let { bool(false) },
                    "physics" to wrap?.let { choose(it, make("NeverScrollableScrollPhysics"), op("null")) },
                    "itemBuilder" to thunk(widget, dynamic(root(op)), "_ctx" to context, name to int))
            if (op.name == "LazyColumn")
                make(
                    "ListView.separated",
                    named =
                        params +
                            ("separatorBuilder" to
                                thunk(
                                    widget,
                                    make("SizedBox", named = mapOf("height" to gap)),
                                    "_ctx" to context,
                                    "_index" to int)))
            else
                make(
                    "GridView.builder",
                    named =
                        params +
                            ("gridDelegate" to
                                make(
                                    "SliverGridDelegateWithFixedCrossAxisCount",
                                    named =
                                        mapOf(
                                            "crossAxisCount" to e.value(op["columns"]),
                                            "mainAxisExtent" to e.value(op["extent"]),
                                            "crossAxisSpacing" to gap,
                                            "mainAxisSpacing" to gap))))
        }

    private fun pixels(v: KtExpression) = KernelBuilder(ir, v).call(e.value(v), "toDouble")

    private fun flex(op: WidgetOp): IrNode {
        val n = op.args["flex"] ?: return KernelBuilder(ir, op.site).int(1)
        val v = n.text.replace("_", "").toIntOrNull()
        if (v != null && (v < 0 || v == 0 && op.name == "Spacer")) ir.fail(n, "invalid flex")
        return e.value(n)
    }

    private fun wrapSite(child: IrNode, m: WidgetOp): IrNode {
        if (!live(m.site)) return wrap(child, m)
        val b = KernelBuilder(ir, m.site)
        return b.make("KAuto.decorate", child, b.thunk(b.widget, wrap(b.read("_child"), m), "_child" to b.widget))
    }

    private fun wrap(child: IrNode, m: WidgetOp): IrNode =
        with(KernelBuilder(ir, m.site)) {
            fun wrapped(target: String, vararg named: Pair<String, IrNode?>) =
                make(target, named = mapOf("child" to child, *named))
            when (m.builtin) {
                null ->
                    op(
                        "static",
                        "name" to m.customName,
                        "unit" to ir.unit(m.fn),
                        "args" to arguments(listOf(child) + m.args.values.map(e::value), emptyMap()))
                "padding" ->
                    wrapped(
                        "Padding",
                        "padding" to
                            (m.args["all"]?.let { make("EdgeInsets.all", pixels(it)) }
                                ?: make(
                                    "EdgeInsets.symmetric",
                                    named =
                                        mapOf(
                                            "horizontal" to pixels(m["horizontal"]), "vertical" to pixels(m["vertical"])))))
                "background" -> wrapped("ColoredBox", "color" to e.value(m["color"]))
                "cornerRadius" -> wrapped("ClipRRect", "borderRadius" to make("BorderRadius.circular", pixels(m["radius"])))
                "fillWidth" -> wrapped("SizedBox", "width" to op("double", "value" to "infinity"))
                "fillHeight" -> wrapped("SizedBox", "height" to op("double", "value" to "infinity"))
                "opacity" -> wrapped("Opacity", "opacity" to e.value(m["value"]))
                "frame" ->
                    wrapped(
                        "SizedBox", "width" to m.args["width"]?.let(::pixels), "height" to m.args["height"]?.let(::pixels))
                "centered" -> wrapped("Center")
                "expanded" -> wrapped("Expanded", "flex" to flex(m))
                "flexible" -> wrapped("Flexible", "flex" to flex(m), "fit" to m.args["fit"]?.let(e::value))
                "positioned" -> {
                    for (axis in listOf(listOf("left", "right", "width"), listOf("top", "bottom", "height"))) {
                        if (m.args.keys.containsAll(axis))
                            ir.fail(m.site, "Positioned accepts at most two of ${axis.joinToString()}")
                    }
                    make("Positioned", named = m.args.mapValues { pixels(it.value) } + ("child" to child))
                }
                "positionedFill" -> wrapped("Positioned.fill")
                "decoration" -> wrapped("DecoratedBox", "decoration" to e.value(m["decoration"]))
                "environment" -> call(e.value(m["key"]), "provide", e.value(m["value"]), child)
                "theme" -> wrapped("Theme", "data" to e.value(m["data"]))
                "defaultTextStyle" -> wrapped("DefaultTextStyle.merge", "style" to e.value(m["style"]))
                "iconTheme" -> wrapped("IconTheme.merge", "data" to e.value(m["data"]))
                "filledButtonTheme" ->
                    wrapped(
                        "FilledButtonTheme",
                        "data" to make("FilledButtonThemeData", named = mapOf("style" to e.value(m["style"]))))
                "onTap" -> wrapped("GestureDetector", "onTap" to e.value(m["action"]))
                "id" ->
                    wrapped(
                        "KeyedSubtree",
                        "key" to make("ValueKey", e.value(m["key"]), types = listOf(IrType("kotlin.String"))))
                else -> ir.fail(m.site, "unknown modifier ${m.name}")
            }
        }

    fun observesModel(type: KType): Boolean {
        val id = (type as? ClassType)?.classifier ?: return false
        return (graph[id]?.supertypes?.singleOrNull() as? ClassType)?.classifier?.key == "kflutter.Observable"
    }
}
