package dev.evilkt.kdart

import dev.evilkt.kmr.type.ClassDeclaration
import dev.evilkt.kmr.type.PropertyDeclaration
import dev.evilkt.kmr.type.propertyReferenceType
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.*

/** A View's state is owned by the mounted element, never by the Kotlin call site. */
internal class KernelViews(
    private val ui: KernelUi,
    private val cls: KtClass,
    private val declaration: ClassDeclaration,
    private val model: Boolean
) {
    private val ir = ui.ir
    private val e = ir.expressions
    private val b = KernelBuilder(ir, cls)
    private val members = mutableListOf<IrNode>()
    private val setup = mutableListOf<IrNode>()
    private val updates = mutableListOf<IrNode>()
    private val signals = b.read(if (model) "kSignals" else "_signals")
    private var inherited = false

    fun lower(): List<IrNode> =
        with(b) {
            val name = ir.name(cls)
            val type = ir.types.classType(cls)
            val params = ir.parameters(cls, cls.primaryConstructorParameters)
            for (p in cls.primaryConstructorParameters) if (!p.hasValOrVar() || p.isMutable || p.hasDefaultValue())
                ir.fail(p, "expected val View parameter")
            cls.declarations.filterIsInstance<KtProperty>().forEach(::property)
            if (model) {
                cls.declarations.filterIsInstance<KtNamedFunction>().forEach { members += ir.function(it) }
                return listOf(klass(name, flutter("KObservable"), params, members, setup))
            }
            val fn = cls.declarations.filterIsInstance<KtNamedFunction>().singleOrNull()
            if (fn == null || fn.name != "body" || !fn.hasModifier(KtTokens.OVERRIDE_KEYWORD) || fn.hasBlockBody())
                ir.fail(cls, "expected override fun body() = ...")
            val input = fn.bodyExpression!!
            val hooks =
                cls.declarations
                    .filterIsInstance<KtClassInitializer>()
                    .flatMap { (it.body as KtBlockExpression).statements }
                    .toMutableList()
            val root = (input as? KtCallExpression)?.let(ui::operation)
            if (root?.builtin == "ui") {
                val prefix =
                    ui.content(root).takeWhile {
                        (it as? KtCallExpression)?.let(ui::operation)?.name in setOf("watch", "effect")
                    }
                ui.registrations += prefix
                hooks += prefix
            }
            hooks.forEach { setup += reaction(it) }
            val reactive = setup.isNotEmpty()
            val stateful = reactive || inherited
            val declarations = mutableListOf<IrNode>()
            val initializer = mutableListOf<IrNode>()
            val stateName = "_${name.removePrefix("_")}State"
            if (stateful) {
                val stateType = IrType("${type.name}#state")
                ir.syntheticType(stateType.name, IrSymbol(stateName, unit = ir.unit(cls)))
                val create = function("createState", flutter("State", type), emptyList(), listOf(ret(new(stateType))))
                declarations += klass(name, flutter("StatefulWidget"), params, listOf(create))
                for (p in params) {
                    val key = p["name"] as String
                    members += getter(key, p["type"] as IrType, read(key, read("widget")))
                }
            }
            if (reactive) {
                members += field("_signals", flutter("KSignals"))
                val rebuild =
                    closure(
                        emptyList(),
                        unit,
                        listOf(
                            branch(
                                read("mounted"),
                                run(call(op("this"), "setState", closure(emptyList(), unit, emptyList()))))))
                val start = mutableListOf(run(call(op("super"), "initState")), set(signals, make("KSignals", rebuild)))
                if (inherited) {
                    members += field("_initialized", bool)
                    initializer += set(read("_initialized"), bool(false))
                    members +=
                        function(
                            "didChangeDependencies",
                            unit,
                            emptyList(),
                            listOf(
                                run(call(op("super"), "didChangeDependencies")),
                                branch(
                                    read("_initialized"), block(listOf(run(call(signals, "inputsChanged")), op("return")))),
                                set(read("_initialized"), bool(true))) + setup)
                } else start += setup
                members += function("initState", unit, emptyList(), start)
                if (params.isNotEmpty()) {
                    val changed =
                        params
                            .map { p ->
                                val key = p["name"] as String
                                binary(read(key, read("_old")), "!==", read(key, read("widget")))
                            }
                            .reduce { l, r -> binary(l, "||", r) }
                    members +=
                        function(
                            "didUpdateWidget",
                            unit,
                            listOf(param("_old", type)),
                            listOf(
                                run(call(op("super"), "didUpdateWidget", read("_old"))),
                                branch(changed, run(call(signals, "inputsChanged")))))
                }
                members +=
                    function(
                        "dispose",
                        unit,
                        emptyList(),
                        listOf(run(call(signals, "dispose")), run(call(op("super"), "dispose"))))
            }
            val bound =
                declaration.declarations.filterIsInstance<PropertyDeclaration>().any { prop ->
                    params.any { it["name"] == prop.name } &&
                        (prop.result.propertyReferenceType() != null || ui.observesModel(prop.result))
                }
            val render = e.value(input)
            val result =
                when {
                    reactive ->
                        call(
                            signals,
                            "build",
                            if (updates.isEmpty()) op("null") else closure(emptyList(), unit, updates),
                            thunk(widget, render))
                    bound -> dynamic(render)
                    else -> render
                }
            members += function("build", widget, listOf(param("context", context)), listOf(ret(result)))
            if (stateful) declarations += klass(stateName, flutter("State", type), emptyList(), members, initializer)
            else declarations += klass(name, flutter("StatelessWidget"), params, members)
            declarations
        }

    private fun property(p: KtProperty) =
        with(KernelBuilder(ir, p)) {
            val field = ir.field(p) ?: ir.fail(p, "missing View property")
            val name = ir.name(p)
            val t = ir.type(p, field.type)
            val d = field.delegate
            if (d == null) {
                members += ir.property(p)
                return@with
            }
            if (d.type.propertyReferenceType() != null) {
                val ref = e.value(p.delegateExpression!!)
                val write = if (field.mutable) run(call(ref, "set", read("_next"))) else null
                members += getter(name, t, call(ref, "get"), write)
                return@with
            }
            val callee =
                (p.delegateExpression as? KtCallExpression)?.let(ui::operation)
                    ?: ir.fail(p, "expected a kFlutter delegate")
            val storage = "_value_$name"
            val slot = read(storage)
            when (callee.name) {
                "environment" -> {
                    inherited = true
                    val read =
                        when (callee.fn.valueParameters.single().typeReference?.text) {
                            "Theme" -> make("Theme.of", read("context"))
                            "CurrentLocale" -> make("Localizations.localeOf", read("context"))
                            "MediaQuery" -> make("MediaQuery.of", read("context"))
                            else -> call(e.value(callee["key"]), "read", read("context"))
                        }
                    members += getter(name, t, read)
                }
                "computed" -> {
                    members += field(storage, flutter("KComputed", t))
                    members += getter(name, t, read("value", slot))
                    setup += set(slot, call(signals, "computed", e.value(callee["read"]), types = listOf(t)))
                }
                "observed" -> {
                    val unwrap =
                        callee.fn.valueParameters.single().typeReference?.text?.startsWith("ValueListenable") == true
                    val actual = if (unwrap) flutter("ValueListenable", t) else t
                    members += field(storage, flutter("KSource", actual))
                    val value = read("current", slot)
                    members += getter(name, t, if (unwrap) read("value", value) else value)
                    val create = callee.args["create"]
                    if (create != null) setup += set(slot, call(signals, "own", e.value(create), types = listOf(actual)))
                    else {
                        val source = callee["source"]
                        if (source is KtCallExpression && ir.declaration(source) is KtConstructor<*>)
                            ir.fail(source, "use observed { Model() } to own an instance")
                        setup += set(slot, call(signals, "select", thunk(actual, e.value(source)), types = listOf(actual)))
                        updates += run(call(slot, "refresh"))
                    }
                }
                "observable",
                "state" -> {
                    if (!field.mutable || d.setValue?.target?.path != DSL_HEADER) ir.fail(p, "expected a writable state")
                    members += field(storage, flutter("KValue", t))
                    val access = read("value", slot)
                    val assign = set(access, read("_next"))
                    val write =
                        if (model) assign
                        else
                            branch(
                                binary(
                                    read("mounted"),
                                    "&&",
                                    op("pre", "operator" to "!", "value" to read("disposed", signals))),
                                assign)
                    members += getter(name, t, access, write)
                    setup += set(slot, call(signals, "cell", e.value(callee["initial"]), types = listOf(t)))
                }
                else -> ir.fail(p, "unknown View delegate")
            }
        }

    private fun reaction(x: KtExpression): IrNode =
        with(KernelBuilder(ir, x)) {
            val operation = (x as? KtCallExpression)?.let(ui::operation) ?: ir.fail(x, "expected kFlutter reaction")
            val isRef = operation.fn.valueParameters.first().typeReference?.text?.startsWith("KProperty0") == true
            fun read(source: KtExpression, t: IrType): IrNode {
                val target = e.value(source)
                return if (isRef) thunk(t, call(target, "get")) else target
            }
            when (operation.name) {
                "watch" -> {
                    val change = operation["change"]
                    val valueType =
                        ir.type(change, ir.shape(change)?.parameters?.firstOrNull() ?: ir.fail(change, "watch shape"))
                    run(
                        call(
                            signals,
                            "watch",
                            read(operation["source"], valueType),
                            e.value(change),
                            named = mapOf("immediate" to operation.args["immediate"]?.let(e::value)),
                            types = listOf(valueType)))
                }
                "effect" -> {
                    val key =
                        operation.args["key"]?.let { input ->
                            if (isRef) read(input, IrType("kotlin.Any", nullable = true))
                            else thunk(IrType("kotlin.Any", nullable = true), e.value(input))
                        } ?: op("null")
                    val action = operation["body"] as? KtLambdaExpression ?: ir.fail(x, "expected effect body")
                    val body =
                        closure(
                            listOf("_effect" to flutter("KEffectScope")),
                            unit,
                            action.bodyExpression!!.statements.map(e::statement))
                    run(call(signals, "effect", key, body))
                }
                else -> ir.fail(x, "unexpected View initializer")
            }
        }
}
