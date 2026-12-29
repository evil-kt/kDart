package dev.evilkt.kdart

import dev.evilkt.kmr.compiler.*
import dev.evilkt.kmr.jvm.K2Frontend
import dev.evilkt.kmr.jvm.K2LiveSession
import dev.evilkt.kmr.jvm.K2Incremental
import kotlin.test.*

class FlutterDslTest {
    // Small host surface for JVM tests. flutter/verify.py also runs against the SDK snapshot.
    private val surface = listOf(
        "Widget", "CrossAxisAlignment", "MainAxisSize", "AlignmentGeometry",
        "IconData", "Color", "ButtonStyle", "FontWeight", "FlexFit",
        "ThemeData", "Locale", "MediaQueryData", "IconThemeData", "TextStyle", "Decoration"
    ).joinToString { """{"name":"$it","opaque":true,"supertypes":[]}""" }

    private fun analyze(code: String): ModuleAnalysis {
        val snapshot = """{"schema":1,"library":"kflutter","dsl":"kflutter","classes":[$surface],"functions":[]}"""
        val source = Source("App.kt", "import kflutter.*\nimport dart.kflutter.*\n" + code.trimIndent())
        val module = ModuleInput("test", "kdart", listOf(source), listOf(Source("surface.json", snapshot)))
        return Frontend(Platforms(listOf(DartPlatform())), K2Frontend()).analyze(module)
    }

    private fun emit(code: String): String {
        val analysis = analyze(code)
        assertTrue(analysis.result.successful, analysis.result.diagnostics.toString())
        return DartEmitter(analysis).generate()
    }

    @Test fun widgetExpressionsNeedNoWrapperAndKeepValueTypes() {
        val source = """
            fun choose(item: Widget): Widget = item
            fun screen(stable: Widget, maybe: Widget?, values: List<Widget>, visible: Boolean) = ui {
                HStack {
                    stable.padding(2)
                    choose(stable).expanded()
                    (maybe ?: stable).centered()
                    values[0]
                    (if (visible) stable else choose(stable)).flexible()
                    when (visible) {
                        true -> stable
                        else -> Text("hidden").bold()
                    }
                }
            }
        """
        val analysis = analyze(source)
        assertTrue(analysis.result.successful, analysis.result.diagnostics.toString())
        val dart = DartEmitter(analysis).generate()
        assertContains(dart, "child: stable")
        assertContains(dart, "values[0]")
        assertContains(dart, "choose(stable)")
        assertContains(dart, "hidden")
        KernelEmitter(analysis).generate()
    }

    @Test fun aTypeParameterRetainsItsWidgetConstraint() {
        val analysis = analyze("fun <T : Widget> render(item: T) = ui { item.padding(3) }")
        assertTrue(analysis.result.successful, analysis.result.diagnostics.toString())
        val bounds = analysis.result.typeParameterBounds
        assertTrue(bounds.values.flatten().any { it.toString().contains("dart.kflutter.Widget") })
        KernelEmitter(analysis).generate()
    }

    @Test fun rejectValuesWhoseResolvedTypeIsNotWidget() {
        for (bad in listOf("42", "value", "maybe", "value.length")) {
            val result = analyze("fun screen(value: String, maybe: Widget?) = ui { VStack { $bad } }")
            assertTrue(result.result.successful, result.result.diagnostics.toString())
            for (lower in listOf<() -> Any>({ DartEmitter(result).generate() }, { KernelEmitter(result).generate() })) {
                val error = assertFailsWith<IllegalStateException> { lower() }
                assertContains(error.message.orEmpty(), "Widget expression")
            }
        }
    }

    @Test fun cachedKernelLoweringTracksHelpersAndRestoresSyntheticTypes() {
        val snapshot = """{"schema":1,"library":"kflutter","dsl":"kflutter","classes":[$surface],"functions":[]}"""
        val imports = "import kflutter.*\nimport dart.kflutter.*\n"
        val model = Source("Model.kt", imports + "class Model : Observable() { var pages by observable(1L) }")
        val panel = Source("Panel.kt", imports + """
            class Panel(val model: Model) : View() {
                override fun body() = ui { Text(title(model)) }
            }
        """.trimIndent())
        val other = Source("Other.kt", imports + """
            class Other : View() {
                private var n by state(1L)
                override fun body() = ui { Text(n.toString()) }
            }
        """.trimIndent())
        val relay = Source("Relay.kt", "fun title(model: Model) = label(model)")
        val dir = kotlin.io.path.createTempDirectory().toFile()
        val live = K2LiveSession()
        val facts = dir.resolve("frontend.json")
        try {
            KernelIrSession().use { session ->
                fun edit(expr: String, refresh: Set<String>): String {
                    val helper = Source("Helper.kt", "fun label(model: Model): String = $expr")
                    val input = ModuleInput("test", "kdart", listOf(model, panel, relay, other, helper),
                        listOf(Source("surface.json", snapshot)))
                    val platforms = Platforms(listOf(DartPlatform()))
                    val phase = K2Incremental(facts, facts, "test", live)
                    val analysis = Frontend(platforms, K2Frontend(phase)).analyze(input)
                    assertTrue(analysis.result.successful, analysis.result.diagnostics.toString())
                    val emitter = KernelEmitter(analysis, session, phase.reused)
                    val program = emitter.generate()
                    val baseline = Frontend(platforms, K2Frontend()).analyze(input)
                    assertEquals(baseline.result, analysis.result)
                    val full = KernelEmitter(baseline).generate()
                    assertEquals(full, program)
                    assertEquals(refresh, emitter.loweredFiles.toSet())
                    session.write(program, dir) { it() }
                    val text = dir.resolve("kernel.json").readText()
                    assertEquals(com.google.gson.Gson().toJson(full) + "\n", text)
                    return text
                }
                val expected = setOf("Panel.kt", "Helper.kt")
                val first = edit("\"fixed\"", expected + setOf("Model.kt", "Relay.kt", "Other.kt"))
                val more = edit("model.pages.toString()", expected)
                assertTrue(more.split("KAuto.node").size > first.split("KAuto.node").size)
                assertEquals(first, edit("\"fixed\"", expected))
            }
        } finally {
            live.close()
            dir.deleteRecursively()
        }
    }

    @Test fun ordinaryTextTracksItsFieldsAndStyleButNotActions() {
        val code = emit("""
            class Panel(val warm: Color, val cold: Color) : View() {
                private var count by state(0)
                override fun body() = ui {
                    VStack {
                        Text("heading")
                        Text("Count: ${'$'}count").foregroundColor(if (count > 0L) warm else cold).padding(6)
                        Button("more") { count++ }
                    }
                }
            }
        """)
        assertEquals(1, code.split("KAuto.node(").size - 1)
        assertContains(code, "child: _d_kflutter.KAuto.node(() => _d_kflutter.Text(")
        assertContains(code, "color: ((count > 0) ? warm : cold)")
        assertContains(code, "onPressed: () => count++")
        assertFalse("KAuto.layout" in code)
    }

    @Test fun attachedStylesChildInputsAndVariableArityStayLocal() {
        val code = emit("""
            class Chip(val level: Long) : View() {
                override fun body() = ui { Text("Level ${'$'}level") }
            }
            class App : View() {
                private var score by state(0)
                override fun body() = ui {
                    HStack {
                        Text("before").padding(if (score > 0L) 2 else 4)
                        if (score > 0L) { Chip(score).expanded(); Spacer() }
                        Text("after")
                    }
                }
            }
        """)
        assertContains(code, "KAuto.decorate(_d_kflutter.Text(\"before\"),")
        assertContains(code, "KPart.branch(() => (score > 0),")
        assertContains(code, "Expanded(flex: 1, child: _d_kflutter.KAuto.node(() => Chip(score)))")
        assertContains(code, "(_children) => _d_kflutter.Row(children: _children")
        assertFalse("SizedBox.shrink" in code)
    }

    @Test fun localExpressionsFollowGettersThroughHelpersAndUseResolvedOrigins() {
        val code = emit("""
            private fun twice(value: Long) = value * 2L
            class Score : View() {
                private var n by state(1L)
                private val derived get() = n + 1L
                override fun body() = ui {
                    val label = twice(derived)
                    VStack {
                        Text("value ${'$'}label")
                        Text("${'$'}label")
                        HStack {
                            val n = "shadow"
                            Text(n)
                        }
                    }
                }
            }
        """)
        assertEquals(1, code.split("KLocal(() => _twice(derived))").size - 1)
        assertEquals(2, code.split("KAuto.node(").size - 1)
        assertContains(code, "final n = \"shadow\"")
        assertContains(code, "_d_kflutter.Text(n)")
    }

    @Test fun callbacksAndWritesKeepOriginalEvaluationScope() {
        val code = emit("""
            class Panel : View() {
                private var count by state(1L)
                override fun body() = ui {
                    val snapshot = count
                    Text("${'$'}snapshot")
                    Button("restore") { count = snapshot }
                    Text("${'$'}{count++}")
                }
            }
        """)
        assertContains(code, "final snapshot = count;")
        assertFalse("KLocal(" in code)
        assertFalse("KAuto.node" in code)
    }

    @Test fun callableInputsAndExplicitGroupsAreDistinct() {
        val code = emit("""
            class LabelView(val read: () -> String) : View() {
                override fun body() = ui { Text(read()) }
            }
            class Panel : View() {
                private var text by state("name")
                override fun body() = ui {
                    LabelView { text }
                    Dynamic { Text(text); Text(text) }
                }
            }
        """)
        assertContains(code, "KAuto.node(() => _d_kflutter.Text(read()))")
        assertEquals(1, code.split("KAuto.node(").size - 1)
        assertEquals(1, code.split("_d_kflutter.KDynamic(").size - 1)
    }

    @Test fun dynamicScopesDeferTheirReadsAndKeepPlacementOutside() {
        val dart = emit("""
            class Meter : View() {
                private var n by state(1)
                override fun body() = ui {
                    VStack {
                        Dynamic {
                            val now = n
                            if (now > 0L) {
                                Text("live")
                                Dynamic { Text("nested") }
                            }
                        }.padding(8).expanded()
                        Dynamic { }
                        Button("next") { n++ }
                    }
                }
            }
        """)
        assertEquals(3, dart.split("_d_kflutter.KDynamic(").size - 1)
        assertContains(dart, "Expanded(flex: 1, child: _d_kflutter.Padding(")
        assertContains(dart, "KDynamic(builder: (_) => _d_kflutter.SizedBox.shrink())")
        assertTrue(dart.indexOf("final now = n") > dart.indexOf("KDynamic(builder:"))
        assertEquals(1, dart.split("final now = n").size - 1)
        assertContains(dart, "onPressed: () => n++")
    }

    @Test fun textAndColorShareOneLocalBuilder() {
        val dart = emit("""
            class Card(val ink: Color) : View() {
                private var name by state("A")
                override fun body() = ui {
                    Text { name }.bold().foregroundColor { ink }.padding(6)
                    Text("plain")
                }
            }
        """)
        assertEquals(1, dart.split("KDynamic(").size - 1)
        assertContains(dart, "child: _d_kflutter.KDynamic(builder: (_) => _d_kflutter.Text(name,")
        assertContains(dart, "color: ink")
        assertContains(dart, "Text(\"plain\")")
    }

    @Test fun dynamicHasItsOwnPlainReceiverAndCheckedBindings() {
        val analysis = analyze("""
            fun leak() = ui { HStack { Dynamic { Text("oops").expanded() } } }
            fun stack() = ui { ZStack { Dynamic { Text("oops").positionedFill() } } }
            fun label() = ui { Dynamic { Text("label") }.bold() }
            fun badText() = ui { Text { 3L } }
            fun badInk() = ui { Text("label").foregroundColor { true } }
        """)
        val text = analysis.input.sources.single().text
        val errors = analysis.result.diagnostics.filter { it.error && it.span?.path == "App.kt" }
        val lines = errors.map { text.take(it.span!!.start).count { ch -> ch == '\n' } + 1 }
        assertTrue(lines.containsAll((3..7).toList()), errors.toString())
    }

    @Test fun nativeSourcesAndComputedValuesHaveOneLifecycle() {
        val code = emit("""
            class Model(val initial: Long) : Observable() {
                var pages by observable(initial)
                val double by computed { pages * 2L }
                fun advance(n: Long) { pages += n }
            }
            class Panel(val source: ValueNotifier<Long>) : View() {
                private val model by observed { Model(1L) }
                private val goal by observed(source)
                private var saved by observable<Long?>(null)
                private val done by computed {
                    val value = goal
                    model.pages >= value
                }
                init {
                    watch(model::pages) { value, old -> if (value > old) saved = value }
                    effect(::goal) { onDispose { saved = null } }
                }
                override fun body() = ui {
                    watch({ done }, immediate = true) { current, _ -> if (current) saved = goal }
                    Button("Go") { model.advance(2L) }
                }
            }
        """)
        assertContains(code, "class Model extends _d_kflutter.KObservable")
        assertContains(code, "kSignals.cell<int>(initial)")
        assertContains(code, "kSignals.computed<int>")
        assertContains(code, "_signals.own<Model>(() => Model(1))")
        assertContains(code, "_signals.select<_d_kflutter.ValueListenable<int>>(() => source)")
        assertContains(code, "return (model.pages >= value);")
        assertContains(code, "_value_goal.refresh()")
        assertContains(code, "_signals.watch(")
        assertContains(code, "immediate: true")
        assertContains(code, "_effect.onDispose(")
        assertContains(code, "model.advance(2)")
        assertContains(code, "_signals.dispose(); super.dispose()")
    }

    @Test fun secondStageTypeErrorsStayInKotlin() {
        val result = analyze("""
            class Broken : View() {
                private var n by state(2L)
                private var invalidComputed by computed { n + 1L }
                private val wrongSource by observed(n)
                init {
                    watch(n) { a: Long, b: Long -> n = a + b }
                    onDispose { n = 0L }
                }
                override fun body() = ui { Text("test") }
            }
            class BadModel : Observable() { var flag by state(true) }
        """)
        val text = result.input.sources.single().text
        val errors = result.result.diagnostics.filter { it.error && it.span?.path == "App.kt" }
        val lines = errors.map { text.take(it.span!!.start).count { c -> c == '\n' } }
        for (part in listOf("invalidComputed", "wrongSource", "watch(n)", "onDispose", "BadModel")) {
            assertTrue(text.lines().indexOfFirst { part in it } in lines, "$part: $errors")
        }
    }

    @Test fun rejectUnstableOwnershipAndConditionalRegistration() {
        val owned = assertFailsWith<IllegalStateException> {
            emit("""
                class Data : Observable()
                class Demo : View() {
                    val data by observed(Data())
                    override fun body() = ui { Text("x") }
                }
            """)
        }
        assertContains(owned.message.orEmpty(), "observed { Model() }")
        val conditional = assertFailsWith<IllegalStateException> {
            emit("""
                class Demo : View() {
                    override fun body() = ui { if (true) { effect { } } }
                }
            """)
        }
        assertContains(conditional.message.orEmpty(), "App.kt:")
    }

    @Test fun referenceDelegatesFollowTheCurrentWidgetAndUseRealTypes() {
        val code = emit("""
            import kotlin.reflect.*
            class Field(val source: KMutableProperty0<String>, val read: KProperty0<Boolean>) : View() {
                private var text by source
                private val flag by read
                private val hint get() = if (flag) text else "Name"
                override fun body() = ui { TextField(hint, ::text) }
            }
            class Panel : View() {
                private var name by state("Ada")
                private var enabled by state(true)
                override fun body() = ui {
                    Field(::name, ::enabled)
                    Toggle("Enabled", this@Panel::enabled)
                }
            }
        """)
        assertContains(code, "class Field extends _d_kflutter.StatelessWidget")
        assertContains(code, "String get text => source.get()")
        assertContains(code, "source.set(_next)")
        assertContains(code, "bool get flag => read.get()")
        assertFalse("set flag(" in code)
        assertContains(code, "KMutableProperty0<String>(() => this.name, (_next) => this.name = _next)")
        assertContains(code, "KBoundTextField(")
        assertContains(code, "SwitchListTile(")
    }

    @Test fun genericsGettersAndTypedEnvironmentUseK2Types() {
        val code = emit("""
            private val Profile = environmentKey<String>()
            class Form : View() {
                private val initial by environment(Profile)
                private var title by state(initial)
                private var swatch by state<Color?>(null)
                private var rows by state(emptyList<String>())
                private val count get() = rows.size
                override fun body() = ui {
                    Text(title)
                    Button("Add") { rows = rows + title }
                    Button("More") { rows = rows + listOf("Y", "Z") }
                }
            }
            fun App() = ui { Form().environment(Profile, "Ada") }
        """)
        assertContains(code, "_Profile.read(context)")
        assertContains(code, "_Profile.provide(")
        assertContains(code, "void didChangeDependencies()")
        assertContains(code, "late final _d_kflutter.KValue<_d_kflutter.Color?> _value_swatch;")
        assertContains(code, "int get count => rows.length")
        assertContains(code, "List<String>.unmodifiable([...rows, title])")
        assertContains(code, "List<String>.unmodifiable([...rows, ...List<String>.unmodifiable(")
    }

    @Test fun wrongBindingsAndEnvironmentAreRejectedByKotlin() {
        val result = analyze("""
            import kotlin.reflect.*
            val token = environmentKey<String>()
            class Bad(val read: KProperty0<String>) : View() {
                private val fixed = true
                private var n by state(0)
                private val text by environment(token)
                override fun body() = ui {
                    Toggle("read only", ::fixed)
                    Toggle("wrong type", ::n)
                    TextField("readonly", read)
                    TextField("plain", text)
                    Text("type").environment(token, 2)
                    Button("write") { text = "oops" }
                }
            }
        """)
        val source = result.input.sources.single().text
        val errors = result.result.diagnostics.filter { it.error && it.span?.path == "App.kt" }
        val lines = errors.map { source.take(it.span!!.start).count { ch -> ch == '\n' } }
        for (part in listOf("read only", "wrong type", "readonly", "plain", "environment(token, 2)", "write")) {
            assertTrue(source.lines().indexOfFirst { part in it } in lines, "$part: $errors")
        }
    }

    @Test fun unsupportedDelegatesAndUnboundPropertiesFailWithLocations() {
        val delegate = assertFailsWith<IllegalStateException> {
            emit("""class Bad : View() { private val label by lazy { "x" }; override fun body() = ui { Text(label) } }""")
        }
        assertContains(delegate.message.orEmpty(), "App.kt:3:")
        val ref = assertFailsWith<IllegalStateException> {
            emit("""class Row(val name: String) : View() { override fun body() = ui { Text(name) } }
                fun ref() = Row::name""")
        }
        assertContains(ref.message.orEmpty(), "bind the receiver")
    }

    @Test fun genericSelfKeepsTheLeafTypeAndModifierOrder() {
        val dart = emit("""
            private fun <S : Element> S.card(): S = this.padding(5).cornerRadius(7)
            fun App(): Widget = ui {
                Text("hello").card().bold().fontSize(19)
                Button("go") {}.card().id("action")
            }
        """)
        assertContains(dart, "_card(_d_kflutter.Text(")
        assertContains(dart, "fontWeight: _d_kflutter.FontWeight.bold")
        assertContains(dart, "ClipRRect(borderRadius:")
        assertContains(dart, "child: _d_kflutter.Padding(")
        assertContains(dart, "child: _card(_d_kflutter.FilledButton(")
    }

    @Test fun invalidReceiversFailInKotlinBeforeGeneration() {
        val analysis = analyze("""
            fun wrongText() = ui { Text("x").padding(4).buttonStyle(TODO()) }
            fun wrongButton() = ui { Button("x") {}.padding(4).bold() }
            fun outside() = VStack { }
            fun wrongChild() = ui { node("not a widget") }
        """)
        val errors = analysis.result.diagnostics.filter { it.error }
        val source = analysis.input.sources.single().text
        val lines = errors.mapNotNull { it.span }.filter { it.path == "App.kt" }
            .map { source.take(it.start).count { c -> c == '\n' } + 1 }
        assertTrue(lines.containsAll((3..6).toList()), errors.toString())
    }

    @Test fun nestedContentAndSlotsEmitEachChildOnce() {
        val dart = emit("""
            private fun UiScope.caption(title: String) {
                Text(title)
                Text("subtitle")
            }
            fun App(): Widget = ui {
                VStack {
                    caption("title")
                    if (true) { Text("first") } else { Text("second") }
                }
            }
        """)
        assertContains(dart, "..._caption(")
        assertContains(dart, "if (true) ...")
        assertContains(dart, "else ...")
        assertEquals(4, dart.split("_d_kflutter.Text(").size - 1)
    }

    @Test fun stateAndStatelessChildrenUseSeparateFlutterLifetimes() {
        val dart = emit("""
            class Action(val label: String, val press: () -> Unit) : View() {
                override fun body() = ui { Button(label) { press() } }
            }
            class Counter : View() {
                private var count by state(0)
                override fun body() = ui { Action("Grow") { count++ }.centered() }
            }
            fun App(): Widget = Counter()
        """)
        assertContains(dart, "class Action extends _d_kflutter.StatelessWidget")
        assertContains(dart, "class Counter extends _d_kflutter.StatefulWidget")
        assertContains(dart, "set count(int next)")
        assertContains(dart, "if (mounted &&")
        assertContains(dart, "Center(child: Action(")
    }

    @Test fun layoutCapabilitiesFollowTheNearestReceiver() {
        val dart = emit("""
            private fun FlexScope.left() { Text("left").padding(2).expanded(2) }
            private fun StackScope.pin() { Text("pin").positioned(left = 7, top = 10) }
            fun App(style: ButtonStyle): Widget = ui {
                VStack {
                    HStack {
                        left()
                        if (true) { Spacer(2) }
                        Button("ok") {}.expanded().buttonStyle(style).id("ok")
                        Text("other").flexible()
                    }
                    ZStack { pin(); Text("bottom").positionedFill() }
                }
            }
        """)
        assertContains(dart, "Expanded(flex: 2, child: _d_kflutter.Padding(")
        assertContains(dart, "Spacer(flex: 2)")
        assertContains(dart, "Flexible(flex: 1, child:")
        assertContains(dart, "Positioned(left: (7).toDouble(), top: (10).toDouble()")
        assertContains(dart, "Positioned.fill(")
        assertContains(dart, "..._left()")
        assertContains(dart, "..._pin()")
    }

    @Test fun rejectReceiverLeaksAndWrappersOutsidePlacementInK2() {
        val result = analyze("""
            fun outside() = ui { Text("x").expanded() }
            fun leak() = ui { HStack { ZStack { Text("x").flexible() } } }
            fun wrong() = ui { VStack { Text("x").positionedFill() } }
            fun slot() = ui { HStack { Button(action = {}) { Text("x").expanded() } } }
            fun scroll() = ui { ScrollView { Spacer() } }
            fun wrongOrder() = ui { HStack { Text("x").expanded().padding(8) } }
            fun duplicate() = ui { ZStack { Text("x").positionedFill().positioned(top = 2) } }
            fun freeTheme() = ui { HStack { Themed { Text("x").expanded() } } }
            fun noPosition() = ui { ZStack { VStack { Text("x").positioned(left = 1) } } }
        """)
        val text = result.input.sources.single().text
        val errors = result.result.diagnostics.filter { it.error && it.span?.path == "App.kt" }
        val lines = errors.map { text.take(it.span!!.start).count { ch -> ch == '\n' } + 1 }
        assertTrue(lines.containsAll((3..11).toList()), errors.toString())
        assertTrue(errors.any { "DSL_SCOPE_VIOLATION" in it.message })
    }

    @Test fun staticPlacementArgumentsAreCheckedBeforeDartEmission() {
        val conflict = assertFailsWith<IllegalStateException> {
            emit("""fun App() = ui { ZStack { Text("x").positioned(left = 0, right = 0, width = 10) } }""")
        }
        assertContains(conflict.message.orEmpty(), "at most two")
        val gap = assertFailsWith<IllegalStateException> {
            emit("""fun App() = ui { HStack { Spacer(0) } }""")
        }
        assertContains(gap.message.orEmpty(), "invalid flex")
    }

    @Test fun styleAndThemeAreFlutterObjects() {
        val code = emit("""
            fun App(data: ThemeData, text: TextStyle, icons: IconThemeData,
                    style: ButtonStyle, deco: Decoration): Widget = ui {
                VStack {
                    Text("title", style = text).bold()
                    Button("go") {}.buttonStyle(style)
                }.theme(data).defaultTextStyle(text).iconTheme(icons)
                    .filledButtonTheme(style).decoration(deco)
            }
        """)
        assertContains(code, "Theme(data: data, child:")
        assertContains(code, "DefaultTextStyle.merge(style: text")
        assertContains(code, "IconTheme.merge(data: icons")
        assertContains(code, "FilledButtonThemeData(style: style)")
        assertContains(code, "TextStyle().merge(text).copyWith(fontWeight:")
        assertContains(code, "DecoratedBox(decoration: deco")
    }
}
