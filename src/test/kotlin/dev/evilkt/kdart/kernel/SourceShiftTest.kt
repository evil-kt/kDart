package dev.evilkt.kdart.kernel

import com.google.gson.JsonParser
import dev.evilkt.kdart.kernel.Kind.*
import java.nio.file.Files
import kotlin.test.*

class SourceShiftTest {
    private fun data(start: Int, name: String = "label"): Json =
        JsonParser.parseString(
                """
        {"schema":2,"name":"demo","types":{},
         "files":[{"path":"Page.kt","unit":"kotlin","declarations":[{"op":"function","key":"f","slots":["body"],"name":"page"}]}],
         "locations":{"f":{"at":$start,"offset":${start+4},"end":${start+28},"parameters":[${start+8}]}},
         "bodies":{"f":{"body":{"op":"read","at":${start+17},"end":${start+22},"name":"$name"}}}}
        """)
            .asJsonObject

    private fun withDeclaration(block: (Declaration) -> Unit) {
        val dir = Files.createTempDirectory("kdart-shift-").toFile()
        try {
            dir.resolve("kernel.json").writeText(data(25).toString())
            dir.resolve("Page.kt").writeText(" ".repeat(25) + "fun page(label: Int) = label")
            dir.resolve("analyzer.json").writeText("""{"libraries":[]}""")
            dir.resolve("target.json").writeText("""{"sdk":"0123456789"}""")
            block(Program(dir).declarations.single())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun movesLocationsWithoutMutatingReferencesOrSharedConstants() = withDeclaration { declaration ->
        val move = assertNotNull(SourceShift.between(data(10), declaration))
        assertEquals(15, move.delta)
        val value = node(LocalVariable, "name" to "label", "at" to 18)
        val reference = variableGet(value, 27)
        val constant = node(IntConstant, "value" to intLiteral(42, 1))
        val tree =
            node(
                Block,
                "at" to 10,
                "end" to 37,
                "statements" to
                    listOf(declareLocal(value), statement(reference), statement(constantExpr(constant, intType, 28))))
        assertTrue(move.canMove(tree))
        move.move(tree)
        assertEquals(33, value.int("at"))
        assertEquals(42, reference.int("at"))
        assertSame(value, reference["variable"])
        assertEquals(1, constant.child("value").int("at"))
        assertEquals(52, tree.int("end"))
    }

    @Test
    fun numericChangesCannotBeTreatedAsLocationOnly() = withDeclaration { declaration ->
        val old = data(10)
        val a = old.child("bodies").child("f").child("body")
        val b = declaration.implementation!!.child("body")
        a.add("value", JsonParser.parseString("9007199254740992"))
        b.add("value", JsonParser.parseString("9007199254740993"))
        assertNull(SourceShift.between(old, declaration))
        a.addProperty("value", -0.0)
        b.addProperty("value", 0.0)
        assertNull(SourceShift.between(old, declaration))
    }

    @Test
    fun rejectsSemanticDifferencesAndNonuniformOffsets() = withDeclaration { declaration ->
        assertNull(SourceShift.between(data(10, "other"), declaration))
        val old = data(10)
        old.child("bodies").child("f").child("body").addProperty("at", 28)
        assertNull(SourceShift.between(old, declaration))
        val shift = assertNotNull(SourceShift.between(data(10), declaration))
        assertFalse(shift.canMove(node(StringLiteral, "at" to 45, "value" to "external")))
    }
}
