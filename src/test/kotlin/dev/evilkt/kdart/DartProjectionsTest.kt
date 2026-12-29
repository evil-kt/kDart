package dev.evilkt.kdart

import dev.evilkt.kmr.compiler.*
import dev.evilkt.kmr.jvm.K2Frontend
import kotlin.test.*

class DartProjectionsTest {
    @Test fun sameSpellingAcrossLibrariesAndFactories() {
        fun library(id: String) = Source("$id.json", """
            {"schema":1,"library":"$id","uri":"package:$id/model.dart",
             "classes":[{"name":"Title","fields":[],"source":"$id.dart","offset":6}],
             "functions":[{"name":"Title","target":"createTitle","source":"$id.dart","offset":42,
             "parameters":[{"name":"s","type":{"library":"dart_core","name":"String","nullable":false}}],
             "type":{"name":"Title","library":"$id","nullable":false}}]}
        """)
        val source = Source("Book.kt", """
            import dart.a.Title as Left
            import dart.b.Title as Right
            fun first() = Left("one")
            fun second() = Right("two")
        """.trimIndent())
        val result = Frontend(Platforms(listOf(DartPlatform())), K2Frontend())
            .analyze(ModuleInput("test", "kdart", listOf(source), listOf(library("a"), library("b")))).result
        assertTrue(result.successful, result.diagnostics.toString())
        val entries = result.external.bindings
        assertEquals(4, entries.map { it.id.source }.distinct().size)
        assertEquals(setOf("class", "factory"), entries.map { it.id.source.declaration.kind }.toSet())
        for ((use, name) in listOf("Left(" to "a", "Right(" to "b")) {
            val binding = assertNotNull(result.external.bindingAt(source.path, source.text.indexOf(use)))
            assertEquals("package:$name/model.dart", binding.id.source.declaration.namespace)
            assertEquals("createTitle", binding.origin.spelling)
            assertEquals("$name.dart", binding.origin.location?.path)
        }
    }
}
