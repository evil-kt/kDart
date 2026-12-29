package dev.evilkt.kdart

import dev.evilkt.kmr.compiler.ModuleInput
import dev.evilkt.kmr.compiler.Source
import dev.evilkt.kmr.jvm.installedPlatforms
import kotlin.test.*

class DartPlatformTest {
    private val platform = installedPlatforms()["kdart"]
    private fun input(json: String) = ModuleInput("sample", "kdart", emptyList(), listOf(Source("api.json", json)))

    @Test fun selectedByKmr() {
        assertIs<DartPlatform>(platform)
        val snapshot = """{"schema":1,"library":"api","functions":[],"classes":[]}"""
        assertEquals("bindings/api.kt", platform.prepare(input(snapshot)).headers.single().path)
    }

    @Test fun refuseUntrustedKeysAndNewerVersions() {
        val snapshot = """{"schema":1,"library":"../bad","functions":[],"classes":[]}"""
        assertFailsWith<IllegalArgumentException> { platform.prepare(input(snapshot)) }
        assertFailsWith<IllegalArgumentException> { platform.prepare(input("""{"schema":2}""")) }
    }

    @Test fun refuseConflictingDefinitions() {
        val first = input("""{"schema":1,"library":"api","functions":[],"classes":[]}""")
        assertFailsWith<IllegalArgumentException> {
            platform.prepare(first.copy(bindings = first.bindings + first.bindings))
        }
    }
}
