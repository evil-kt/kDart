package dev.evilkt.kdart

import dev.evilkt.kmr.compiler.*
import dev.evilkt.kmr.jvm.K2Frontend
import kotlin.test.*

class KernelEmitterTest {
    private fun compile(source: String, extra: String? = null, sdk: Boolean = false): IrProgram {
        val snapshot = """{"libraries":[${extra.orEmpty()}],"sdk":$sdk}"""
        val input =
            ModuleInput(
                "unit",
                "kdart",
                listOf(Source("Example.kt", source.trimIndent())),
                listOf(Source("analyzer.json", snapshot)))
        val result = Frontend(Platforms(listOf(DartPlatform())), K2Frontend()).analyze(input)
        assertTrue(result.result.successful, result.result.diagnostics.toString())
        return KernelEmitter(result).generate()
    }

    private fun operations(tree: Any?): List<Map<*, *>> =
        when (tree) {
            is Map<*, *> -> listOf(tree) + tree.values.flatMap(::operations)
            is List<*> -> tree.flatMap(::operations)
            else -> emptyList()
        }

    @Test
    fun kotlinOriginAndResolvedImportsSurviveAlias() {
        val library =
            """{"schema":1,"library":"foreign","classes":[],"functions":[
            {"name":"page","parameters":[],"type":{"library":"dart_core","name":"int","nullable":false}}]}"""
        val text = "import dart.foreign.page as here\n// 📚\nfun next() = here() + 1L"
        val ir = compile(text, library)
        assertEquals(2, ir.schema)
        val fn = ir.files.single().declarations.single()
        assertEquals(IrType("kotlin.Long"), fn["type"])
        val call = operations(ir.bodies).single { it["op"] == "import" }
        assertEquals(text.indexOf("here()"), call["at"])
        assertEquals("page", call["name"])
        assertEquals("foreign", call["library"])
        assertEquals("next", fn["name"])
    }

    @Test
    fun dartTypesKeepTheirLibraryEvenWithRenamedImports() {
        val library = """{"schema":1,"library":"book","classes":[{"name":"Page","fields":[]}],"functions":[]}"""
        val ir = compile("import dart.book.Page as Leaf\nfun keep(leaf: Leaf): Leaf = leaf", library)
        val fn = ir.files.single().declarations.single()
        assertEquals(IrType("dart.book.Page"), fn["type"])
        assertEquals(fn["type"], operations(fn).single { it["op"] == "param" }["type"])
    }

    @Test
    fun bodiesAreOperationsAndCarryNullableClosureResults() {
        val ir =
            compile(
                """
            fun read(index: Map<String,Int>): (String)->Int? = { key ->
                val name = key.trim()
                if(name.isEmpty()) null else index[name]
            }
        """)
        val ops = operations(ir.files.single().declarations) + operations(ir.bodies)
        val lambda = ops.single { it["op"] == "lambda" }
        assertEquals(IrType("kotlin.Int", nullable = true), lambda["type"])
        assertEquals(2, ops.count { it["op"] == "return" })
        assertTrue(ops.any { it["op"] == "index" })
        assertTrue(ops.any { it["op"] == "choose" })
        assertFalse(ops.any { it.keys.any { key -> key in setOf("source", "dart", "snippet") } })
    }

    @Test
    fun sdkInstanceClassAndSuspendCallHaveExplicitOwners() {
        val ir =
            compile(
                """
            import kdart.*
            class Holder(private val first: String) {
                suspend fun read(): String = completed(first).await()
            }
            suspend fun use(h: Holder) = h.read()
        """,
                sdk = true)
        val ops = operations(ir.files.single().declarations) + operations(ir.bodies)
        assertTrue(ops.any { it["op"] == "class" && it["name"] == "Holder" })
        assertTrue(ops.any { it["op"] == "read" && it["name"] == "_first" })
        assertTrue(ops.any { it["op"] == "invoke" && it["name"] == "read" && it["suspend"] == true })
        assertTrue(ops.any { it["op"] == "builtin" && it["symbol"] == "kdart.completed" })
    }

    @Test
    fun bodyEditsDoNotPerturbIdentityOrApi() {
        val a = compile("fun label(id: Int = 2) = id + 1\nfun call() = label()")
        val b = compile("// move the declarations\nfun label(id: Int = 2) = id + 1000\nfun call() = label()")
        val c = compile("fun label(id: Int = 3) = id + 1\nfun call() = label()")
        assertEquals(a.files, b.files)
        assertEquals(a.bodies.keys, b.bodies.keys)
        assertNotEquals(a.locations, b.locations)
        assertNotEquals(a.bodies, b.bodies)
        assertNotEquals(a.files, c.files)
        assertTrue(
            a.dependencies.any {
                it.site == DependencySite.IMPLEMENTATION && it.to.key == a.files.single().declarations.first()["key"]
            })
    }

    @Test
    fun unsupportedCodeFailsAtOriginalSource() {
        val error = assertFailsWith<IllegalStateException> { compile("fun bad() = object { val x=1 }") }
        assertContains(error.message.orEmpty(), "Example.kt:")
        assertContains(error.message.orEmpty(), "Kernel backend")
    }

    @Test
    fun anExternalHeaderCannotSmuggleCodeOrBreakOutOfAnImport() {
        for (text in
            listOf(
                "@file:kdart.DartApi(\"../x.dart\")\nexternal fun read(): String",
                "@file:kdart.DartApi(\"ok.dart\")\nfun read() = 42",
                "@file:kdart.DartApi(\"ok.dart\")\n@kdart.DartName(\"foo()\") external fun read(): String")) {
            assertFailsWith<IllegalStateException> { compile(text, sdk = true) }
        }
    }
}
