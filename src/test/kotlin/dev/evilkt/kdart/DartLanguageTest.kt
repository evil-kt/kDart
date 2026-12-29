package dev.evilkt.kdart

import dev.evilkt.kmr.compiler.*
import dev.evilkt.kmr.jvm.K2Frontend
import kotlin.test.*

class DartLanguageTest {
    private fun analyze(vararg sources: Source, units: String = "{}"): ModuleAnalysis {
        // Unit fixtures model Analyzer output. End-to-end tests load the installed SDK.
        val api = """{"libraries":[],"sdk":true,"units":$units,"generated":[
            {"package":"dart.core","uri":"dart:core","body":"class FormatException : Exception()"},
            {"package":"dart.js_interop","uri":"dart:js_interop","body":
              "interface JSAny\ninterface JSString : JSAny\ninterface JSPromise<T : JSAny?> : JSAny"}
        ]}"""
        val input = ModuleInput("sample", "kdart", sources.toList(), listOf(Source("api.json", api)))
        return Frontend(Platforms(listOf(DartPlatform())), K2Frontend()).analyze(input)
    }

    private fun compile(vararg sources: Source, units: String = "{}"): Map<String, String> {
        val analysis = analyze(*sources, units = units)
        assertTrue(analysis.result.successful, analysis.result.diagnostics.toString())
        val emitter = DartEmitter(analysis)
        emitter.generate()
        return emitter.generatedUnits
    }

    private fun emit(code: String) =
        compile(Source("App.kt", "import kdart.*\n" + code.trimIndent())).getValue("kotlin.g.dart")

    @Test
    fun nullableCallbackResultsAndReferencesKeepTheirTypes() {
        val dart =
            emit(
                """
            class Index(val rows: Map<String, Int>) {
                fun lookup(): (String) -> Int? = { id ->
                    val key = id.trim()
                    if (key.isEmpty()) null else rows[key]
                }
                fun apply(input: String, read: (String) -> Int?) = read(input)
                fun first(key: String) = apply(key, lookup())
            }
        """)
        assertContains(dart, "int? Function(String) lookup()")
        assertContains(dart, "final key = id.trim(); return ")
        assertContains(dart, "rows[key]")
        assertContains(dart, "read(input)")
    }

    @Test
    fun suspensionAndInheritedArgumentsAreResolvedByK2() {
        val dart =
            emit(
                """
            import dart.core.FormatException
            interface Target {
                suspend fun read(id: Int, @DartNamed limit: Int = 3): String
            }
            class Source(val value: Future<String>) : Target {
                override suspend fun read(id: Int, limit: Int): String {
                    try {
                        if (id >= limit) throw FormatException()
                        return value.await()
                    } catch (_: FormatException) {
                        return ""
                    }
                }
            }
            suspend fun query(target: Target) = target.read(1, limit = 4)
            fun run(target: Target) = future {
                val value = query(target)
                value.length
            }
        """)
        assertContains(dart, "Future<String> read(int id, {int limit = 3}) async")
        assertContains(dart, "on FormatException catch (_)")
        assertContains(dart, "return (await value);")
        assertContains(dart, "(await target.read(1, limit: 4))")
        assertContains(dart, "return value.length;")
    }

    @Test
    fun initOrderAndNamedConstructorDefaultsSurviveLowering() {
        val dart =
            emit(
                """
            @DartNamed class Example(val label: String, var start: Int = 2) {
                val data = mutableListOf<String>()
                init { data.add(label) }
                val populated = data.isNotEmpty()
            }
            fun make() = Example("abc")
        """)
        assertContains(dart, "Example({required this.label, this.start = 2})")
        assertContains(dart, "Example(label: \"abc\")")
        assertTrue(dart.indexOf("this.data =") in 0 until dart.indexOf("data.add(label)"))
        assertTrue(dart.indexOf("data.add(label)") < dart.indexOf("this.populated ="))
    }

    @Test
    fun separateEntryAndDomainOnlyImportWhatTheyUse() {
        val files =
            compile(
                Source("Model.kt", "class Model(val title: String)"),
                Source("Use.kt", "fun label() = Model(\"page\").title"),
                Source("Main.kt", "fun main() { label() }"),
                units = """{"domain":["Model.kt"],"main":["Main.kt"]}""")
        assertEquals(setOf("domain.g.dart", "kotlin.g.dart", "main.dart"), files.keys)
        assertFalse("import " in files.getValue("domain.g.dart"))
        assertContains(files.getValue("kotlin.g.dart"), "import 'domain.g.dart';")
        assertContains(files.getValue("main.dart"), "import 'kotlin.g.dart';")
        assertFalse("domain.g.dart" in files.getValue("main.dart"))
    }

    @Test
    fun conditionalImportsAndBrowserExternalsAreDeclarations() {
        val units =
            compile(
                Source(
                    "Api.kt",
                    """
                @file:kdart.DartApi("io.g.dart", "web.g.dart")
                @kdart.DartName("getPlatform") external fun platform(): String
            """
                        .trimIndent()),
                Source("Use.kt", "fun current() = platform()"),
                Source(
                    "Web.kt",
                    """
                import kdart.*
                import dart.js_interop.*
                @DartJS("host.read") external fun read(): JSPromise<JSString?>
            """
                        .trimIndent()),
                units = """{"web":["Web.kt"]}""")
        val main = units.getValue("kotlin.g.dart")
        assertContains(main, "import 'io.g.dart' if (dart.library.js_interop) 'web.g.dart'")
        assertContains(main, ".getPlatform()")
        assertFalse("dart:js_interop" in main)
        val js = units.getValue("web.g.dart")
        assertContains(js, ".JS('host.read') external ")
        assertContains(js, "import 'dart:js_interop'")
    }

    @Test
    fun refuseUntrustedNamesInvalidUnitsAndInlineHeaderCode() {
        for (text in
            listOf(
                """@file:kdart.DartApi("../bad.dart")
                external fun call(): String""",
                """@file:kdart.DartApi("ok.dart")
                fun call() = 2""",
                """@file:kdart.DartApi("ok.dart")
                @kdart.DartName("run()") external fun call(): String""",
                """@kdart.DartJS("host.read()") external fun call(): String""")) {
            assertFailsWith<IllegalStateException> { compile(Source("Bad.kt", text)) }
        }
        for (units in
            listOf(
                """{"../out":["X.kt"]}""",
                """{"kotlin":["X.kt"]}""",
                """{"out":[]}""",
                """{"a":["X.kt"],"b":["X.kt"]}""",
                """{"out":["Missing.kt"]}""")) {
            assertFailsWith<IllegalArgumentException> { compile(Source("X.kt", "fun value() = 1"), units = units) }
        }
    }

    @Test
    fun preservePrivateStorageCallbacksAndPublicReaders() {
        val dart =
            emit(
                """
            class Store(private val key: String) {
                private var ready = false
                var label = ""
                    private set
                private fun save() {
                    ready = true
                    label = key
                }
                fun action(): () -> Unit = ::save
            }
            fun caption(store: Store) = store.label
        """)
        assertContains(dart, "final String _key;")
        assertContains(dart, "late bool _ready;")
        assertContains(dart, "String get label => _label;")
        assertContains(dart, "_label = _key;")
        assertContains(dart, "void _save()")
        assertContains(dart, "=> _save;")
        assertContains(dart, "store.label")
    }

    @Test
    fun generatedFlutterEntryMustDefineAnExecutableMain() {
        for (code in listOf("fun start() {}", "fun main() = 1", "private fun main() {}")) {
            val failure = assertFailsWith<IllegalArgumentException> {
                compile(Source("Main.kt", code), units = """{"main":["Main.kt"]}""")
            }
            assertContains(failure.message.orEmpty(), "public fun main()")
        }
    }

    @Test
    fun wrongSdkCallsFailBeforeEmission() {
        val input = Source("Bad.kt", "import kdart.*\nfun bad() = Duration(seconds = \"oops\")")
        assertFalse(analyze(input).result.successful)
    }
}
