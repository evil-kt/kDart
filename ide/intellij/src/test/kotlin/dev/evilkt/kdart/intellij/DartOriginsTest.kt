package dev.evilkt.kdart.intellij

import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class DartOriginsTest {
    private fun project(test: (DartProject, File) -> Unit) {
        val root = createTempDirectory("binding-index-").toFile()
        try {
            root.resolve("kdart.json").writeText("""{"name":"sample","kotlin":["Page.kt"],"libraries":["api.dart"]}""")
            root.resolve("Page.kt").writeText("fun page() = 1")
            root.resolve("api.dart").writeText("class Title {}")
            val output = root.resolve("out")
            output.resolve("bindings").mkdirs()
            test(DartProject(root), output)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun typeAndFactoryOfSameNameRemainDistinct() = project { target, out ->
        out.resolve("analyzer.json").writeText("""
            {"libraries":[{"library":"api",
             "classes":[{"name":"Title","source":"api.dart","offset":6}],
             "functions":[{"name":"Title","target":"createTitle","source":"api.dart","offset":23}]}]}
        """)
        out.resolve("fir.json").writeText("""
            {"declarations":[
             {"name":"Title","origin":{"path":"bindings/api.kt","start":10,"end":30}},
             {"name":"Title","type":"dart.api.Title","origin":{"path":"bindings/api.kt","start":40,"end":80}}]}
        """)
        out.resolve("bindings/members.json").writeText("[]")
        val links = dartOrigins(target, out)
        assertEquals(listOf("Title", "createTitle"), links.map { it.name })
        assertEquals(listOf(6, 23), links.map { it.offset })
        assertEquals(listOf(10, 40), links.map { it.declaration.start })
    }

    @Test fun packagePathsResolveFromTheManifest() = project { target, out ->
        out.resolve(".kdart-cache").mkdirs()
        out.resolve(".kdart-cache/package_config.json").writeText("""
            {"packages":[{"name":"demo","rootUri":"../../","packageUri":"./"}]}
        """)
        out.resolve("analyzer.json").writeText("""
            {"libraries":[{"library":"api","classes":[{"name":"A","fields":[
             {"name":"Title","source":"package:demo/api.dart","offset":6},
             {"name":"unsafe","source":"package:demo/../api.dart","offset":0}]}]}]}
        """)
        out.resolve("fir.json").writeText("""{"declarations":[]}""")
        out.resolve("bindings/members.json").writeText("""
            [{"owner":"A","name":"Title","origin":{"path":"bindings/api.kt","start":10,"end":30}},
             {"owner":"A","name":"unsafe","origin":{"path":"bindings/api.kt","start":45,"end":70}}]
        """)
        val link = dartOrigins(target, out).single()
        assertEquals("Title", link.name)
        assertEquals(target.root.resolve("api.dart").canonicalFile, link.file)
    }

    @Test fun incomingLinksAreRestrictedToTheProject() = project { target, out ->
        target.root.resolve("main.dart").writeText("main() => page();")
        out.resolve("links.json").writeText("""
            [{"name":"page","use":{"path":"main.dart","start":10},"target":{"path":"Page.kt","start":0,"end":14}},
             {"name":"h","use":{"path":"main.dart","start":0},"target":{"path":"Hidden.kt","start":0,"end":3}}]
        """)
        val link = dartCalls(target, out).single()
        assertEquals("Page.kt", link.target.name)
        assertEquals(10, link.start)
    }
}
