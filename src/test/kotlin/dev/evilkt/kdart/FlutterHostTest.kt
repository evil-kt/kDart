package dev.evilkt.kdart

import dev.evilkt.kmr.compiler.*
import dev.evilkt.kmr.jvm.K2Frontend
import kotlin.test.*

class FlutterHostTest {
    private val api = listOf(
        "Widget", "CrossAxisAlignment", "MainAxisSize", "AlignmentGeometry", "IconData", "Color",
        "ButtonStyle", "FontWeight", "FlexFit", "ThemeData", "Locale", "MediaQueryData", "IconThemeData",
        "TextStyle", "Decoration"
    ).joinToString { """{"name":"$it","opaque":true,"supertypes":[]}""" }
    private val stringType = """{"library":"dart_core","name":"String","nullable":false}"""
    private val snapshot = """
        {"libraries":[
          {"schema":1,"library":"kflutter","dsl":"kflutter","classes":[$api],"functions":[]},
          {"schema":1,"library":"host","classes":[
            {"name":"Model","fields":[
              {"name":"labels","writable":false,"type":{"list":$stringType,"nullable":false}}
            ],"methods":[
              {"name":"pick","parameters":[{"name":"title","type":$stringType}],
               "type":{"library":"dart_core","name":"void","nullable":false}}
            ]}
          ],"functions":[
            {"name":"badge","parameters":[{"name":"title","type":$stringType}],
             "type":{"library":"kflutter","name":"Widget","nullable":false}}
          ]}
        ]}
    """.trimIndent()

    private fun analyze(code: String): ModuleAnalysis {
        val source = Source("Host.kt", "import dart.kflutter.*\nimport dart.host.*\nimport kflutter.*\n" + code.trimIndent())
        val module = ModuleInput("test", "kdart", listOf(source), listOf(Source("api.json", snapshot)))
        return Frontend(Platforms(listOf(DartPlatform())), K2Frontend()).analyze(module)
    }

    private fun emit(source: String): String {
        val analysis = analyze(source)
        assertTrue(analysis.result.successful, analysis.result.diagnostics.toString())
        return DartEmitter(analysis).generate()
    }

    @Test fun directDartWidgetAndTypedMemberStayOnTheirReceiver() {
        val output = emit("""
            fun screen(model: Model) = ui {
                HStack {
                    badge("shelf").fillWidth().opacity(0.8).expanded()
                    Button("read") { model.pick(model.labels[0]) }
                }
            }
        """)
        assertContains(output, "_d_host.badge(\"shelf\")")
        assertContains(output, "model.pick(model.labels[0])")
        assertContains(output, "Expanded(flex: 1")
        assertContains(output, "Opacity(opacity: 0.8")
        assertContains(output, "SizedBox(width: double.infinity")
    }

    @Test fun nativeMethodArgumentsAndPlacementAreCheckedByK2() {
        for (bad in listOf(
            "fun wrong(input: Model) = input.pick(22L)",
            "fun wrong(input: Model) = input.noSuchMethod()",
            "fun wrong(input: Model) { input.labels = listOf(\"other\") }",
            "fun wrong() = ui { ZStack { badge(\"x\").expanded() } }",
            "fun wrong() = ui { LazyColumn(1) { badge(\"x\").expanded() } }"
        )) assertFalse(analyze(bad).result.successful, bad)
    }

    @Test fun loopAndLazyChildrenKeepTheirOwnIndicesAndTextOverflow() {
        val output = emit("""
            fun screen(model: Model, wrap: Boolean) = ui {
                VStack {
                    for (title in model.labels) {
                        if (title.isNotBlank()) { Text(title).maxLines(2) }
                    }
                    LazyColumn(model.labels.size, spacing = 3, shrinkWrap = true) { row ->
                        Text(model.labels[row]).singleLine()
                    }
                    LazyGrid(model.labels.size, 3, 160.0, 6, wrap) { n ->
                        badge(model.labels[n])
                    }.expanded()
                }
            }
        """)
        assertContains(output, "for (final title in model.labels)")
        assertContains(output, "maxLines: 2, overflow: _d_kflutter.TextOverflow.ellipsis")
        assertContains(output, "maxLines: 1, overflow: _d_kflutter.TextOverflow.ellipsis")
        assertContains(output, "ListView.separated")
        assertContains(output, "GridView.builder")
        assertContains(output, "crossAxisCount: 3")
        assertContains(output, "itemCount: model.labels.length")
        assertContains(output, "model.labels[row]")
        assertContains(output, "model.labels[n]")
        assertContains(output, "physics: wrap ? const _d_kflutter.NeverScrollableScrollPhysics() : null")
    }

    @Test fun whenRowsFilterAndPaginationUseResolvedLibraryCalls() {
        val output = emit("""
            fun selectRows(model: Model, text: String, offset: Int): List<String> {
                val query = text.trim().lowercase()
                val list = model.labels.filter { title ->
                    val word = title.lowercase()
                    when {
                        title.isBlank() -> false
                        query.isEmpty() -> true
                        else -> word.contains(query)
                    }
                }
                return list.drop(offset).take(50)
            }
            fun show(model: Model, action: String) {
                when (action.trim()) {
                    "shelf", "reading" -> model.pick("picked")
                    "back" -> return
                }
            }
        """)
        assertContains(output, ".where((title)")
        assertContains(output, "word.contains(query)")
        assertContains(output, ".skip(offset).toList(growable: false).take(50)")
        assertEquals(1, output.split("action.trim()").size - 1)
        assertContains(output, " || ")
    }
}
