package dev.evilkt.kdart.kernel

import dev.evilkt.kdart.kernel.Kind.*
import java.nio.file.Files
import kotlin.test.*

class KernelCodecTest {
    private val revision = "0123456789"
    private val library = Ref("package:reader/kotlin.g.dart")
    private val uri = "org-dartlang-kdart:/reader/Main.kt"
    private val main = library.member("methods", "main")
    private val source = KernelSource.fromText(uri, "// 📖\nfun main() = Unit\n", library.name)

    private fun program(): Node {
        val variable =
            node(
                LocalVariable,
                "name" to "label",
                "type" to stringType,
                "flags" to 5,
                "initializer" to node(StringLiteral, "value" to "编号 📖 " + 0xD800.toChar()))
        val read = variableGet(variable, 8)
        val body = node(Block, "statements" to listOf(declareLocal(variable), statement(read), node(ReturnStatement)))
        val fn = function(emptyList(), emptyList(), 0, voidType, false, 6, 19)
        fn["body"] = body
        val proc =
            node(
                Procedure,
                "uri" to uri,
                "ref" to main,
                "name" to DartName("main"),
                "function" to fn,
                "flags" to 1,
                "at" to 6)
        return node(
            Library,
            "ref" to library,
            "name" to "reader",
            "major" to 3,
            "minor" to 14,
            "flags" to 4,
            "uri" to uri,
            "procedures" to listOf(proc))
    }

    private fun encode(module: Node = program()) = KernelWriter(revision).encode(listOf(module), listOf(source), main)

    @Test
    fun sharedTablesAreByteCheckedAgainstTheFinalComponent() {
        val host = KernelReader(encode(), revision)
        val id = Ref("package:reader/data.g.dart")
        val extra = KernelSource.fromText("org-dartlang-kdart:/reader/Data.kt", "val ready = true", id.name)
        val child = node(Library, "ref" to id, "major" to 3, "minor" to 14, "uri" to extra.uri, "flags" to 4)
        val writer = KernelWriter(revision, host)
        val expected = writer.encode(listOf(child), listOf(extra), main)
        val tmp = Files.createTempFile("kdart-shared-", ".dill").toFile()
        try {
            assertTrue(writer.writePortable(tmp, listOf(child), listOf(extra), main, emptyMap()))
            val bytes = tmp.readBytes()
            assertContentEquals(expected, bytes)
            val app = KernelReader(bytes, revision, host)
            app.validate()
            assertEquals(KernelReader(bytes).names, app.names)
            for (at in listOf(app.offsets[0], app.nameStart, app.stringIndexStart, app.stringDataStart)) {
                val bad = bytes.copyOf()
                bad[at] = (bad[at].toInt() xor 1).toByte()
                assertFailsWith<IllegalArgumentException> { KernelReader(bad, revision, host) }
            }
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun typedRoundTripPreservesIdentityAndWtf8() {
        val bytes = encode()
        val r = KernelReader(bytes, revision)
        r.validate()
        val lib = r.load(library)
        assertEquals(main, r.main)
        val fn = lib.nodes("procedures").single().function
        val lines = fn.child("body").nodes("statements")
        val variable = lines.first().child("declaration").child("variable")
        assertSame(variable, lines[1].child("expression")["variable"])
        assertEquals("编号 📖 " + 0xD800.toChar(), variable.child("initializer").string("value"))
        assertContentEquals(intArrayOf(0, 6, 24), r.source(0).lines)
        assertContentEquals(source.bytes, r.source(0).bytes)
        assertContentEquals(bytes, encode(lib))
    }

    @Test
    fun overlayPreservesOffsetsConstantsAndPrivacyAcrossLibraries() {
        fun slot(lib: Ref, u: String, number: Long): Node {
            val field =
                node(
                    Field,
                    "name" to DartName("_id", lib),
                    "uri" to u,
                    "flags" to 6,
                    "type" to intType,
                    "ref" to lib.member("fields", "_id"),
                    "getter" to lib.member("getters", "_id"),
                    "initializer" to constantExpr(node(IntConstant, "value" to intLiteral(number)), intType, 0))
            return node(
                Library, "ref" to lib, "major" to 3, "minor" to 14, "uri" to u, "fields" to listOf(field), "flags" to 4)
        }
        val b = KernelReader(encode(slot(library, uri, 3L)))
        val extra = Ref("package:reader/secondary.g.dart")
        val other = KernelSource.fromText("org-dartlang-kdart:/reader/Other.kt", "val i = 4", extra.name)
        val out = KernelWriter(revision, b).encode(listOf(slot(extra, other.uri, Long.MAX_VALUE)), listOf(other), null)
        val r = KernelReader(out, revision, b)
        r.validate()
        val corrupted = out.copyOf()
        val initial = r.sections[1] + r.constantOffsets.first()
        corrupted[initial] = (corrupted[initial].toInt() xor 1).toByte()
        assertFailsWith<IllegalArgumentException> { KernelReader(corrupted, revision, b) }
        assertContentEquals(b.bytes.copyOfRange(b.offsets[0], b.offsets[1]), out.copyOfRange(r.offsets[0], r.offsets[1]))
        val scope = KernelScope(r)
        val a = scope.member(library, "_id")!!
        val c = scope.member(extra, "_id")!!
        assertNotEquals(a.ref(), c.ref())
        assertNull(scope.member(extra, "_id", privateLibrary = library))
        assertEquals(Long.MAX_VALUE.toString(), c.child("initializer").child("constant").child("value").string("value"))
        assertEquals(2, r.sources.size)
        assertFailsWith<IllegalArgumentException> { KernelWriter(revision, b).encode(listOf(program()), emptyList(), null) }
    }

    @Test
    fun metadataFollowsNodeIdentityAndKeepsExistingPayloads() {
        val lib = program()
        val proc = lib.nodes("procedures").single()
        val raw =
            listOf(
                KernelMetadata("example.signature", proc, byteArrayOf(1, 2, 3)),
                KernelMetadata("example.other", lib, byteArrayOf(4)))
        val writer = KernelWriter(revision)
        val base = KernelReader(writer.encode(listOf(lib), listOf(source), main, raw))
        val extra = Ref("package:reader/data.g.dart")
        val child = node(Library, "ref" to extra, "major" to 3, "minor" to 14, "uri" to "data.kt", "flags" to 4)
        val additional = listOf(KernelMetadata("example.signature", child, byteArrayOf(5, 6)))
        val bytes = KernelWriter(revision, base).encode(listOf(child), emptyList(), main, additional)
        val r = KernelReader(bytes)
        r.validate()
        val original = base.load(library).nodes("procedures").single().binaryOffset
        val current = r.load(library).nodes("procedures").single().binaryOffset
        assertEquals(original, current)
        assertContentEquals(byteArrayOf(1, 2, 3), r.metadataPayload("example.signature", current))
        assertContentEquals(byteArrayOf(4), r.metadataPayload("example.other", r.load(library).binaryOffset))
        assertContentEquals(byteArrayOf(5, 6), r.metadataPayload("example.signature", r.load(extra).binaryOffset))
        assertNull(r.metadataPayload("example.other", current))
        assertFailsWith<IllegalArgumentException> { writer.encode(listOf(lib), listOf(source), main, raw + raw.first()) }
        assertFailsWith<IllegalStateException> { writer.encode(listOf(lib), listOf(source), main, additional) }
    }

    @Test
    fun publishingRelocatesReferencesButNeverAUserStringWithTheSameSpelling() {
        val lib = program().copy("uri" to library.name)
        val fn = lib.nodes("procedures").single().function
        fn["body"] = statement(node(StringLiteral, "value" to library.name))
        val extra = KernelSource.fromText(library.name, "main", library.name)
        val component = KernelReader(KernelWriter(revision).encode(listOf(lib), listOf(source, extra), main))
        val writer = KernelWriter(revision, component)
        val updated = Ref("package:published/entry.dart")
        val r = KernelReader(writer.relocate(mapOf(library.name to updated.name)))
        r.validate()
        assertEquals(updated.member("methods", "main"), r.main)
        val originalText = r.load(updated).nodes("procedures").single().function.child("body").child("expression")
        assertEquals(library.name, originalText.string("value"))
        assertEquals(updated.name, r.fileUri(updated))
        assertEquals(updated.name, r.source(r.sources.indexOf(uri)).importUri)
        assertContentEquals(component.bytes, writer.relocate(mapOf(uri to uri)))
        assertFailsWith<IllegalArgumentException> { writer.relocate(mapOf(uri to library.name)) }
    }

    @Test
    fun rejectsUnsupportedHeadersAndUnboundUses() {
        val bytes = encode()
        assertFailsWith<IllegalArgumentException> { KernelReader(bytes, "1123456789") }
        assertFailsWith<IllegalArgumentException> { KernelReader(bytes.copyOf(bytes.size - 2)) }
        assertFailsWith<IllegalArgumentException> { KernelReader(bytes.clone().apply { this[0] = 0 }) }
        assertFailsWith<IllegalArgumentException> { KernelReader(bytes.clone().apply { this[7] = 0 }) }
        val lib = program()
        lib.nodes("procedures").single().function["body"] = returnValue(variableGet(Node(LocalVariable)))
        assertFailsWith<IllegalStateException> { encode(lib) }
    }

    @Test
    fun concatenatedComponentIndexesAreRelativeToTheirHeaders() {
        val file = Files.createTempFile("kernel-", ".dill")
        try {
            Files.write(file, encode() + encode())
            val parts = KernelReader.components(file.toFile(), revision).toList()
            assertEquals(2, parts.size)
            for (part in parts) {
                part.validate()
                assertEquals(main, part.main)
                assertEquals(uri, part.fileUri(library))
            }
        } finally {
            Files.deleteIfExists(file)
        }
    }

    @Test
    fun substitutionsDoNotCaptureStructuralParameters() {
        val a = node(TypeParameterType, "index" to 0)
        val b = node(TypeParameterType, "index" to 1)
        val parameter =
            node(TypeParameter, "name" to "R", "bound" to objectNullable, "default" to dynamicType, "variance" to 4)
        val raw = functionType(listOf(b), builtin("Map", a, b.nullable()), params = listOf(parameter))
        val bound = raw.substitute(listOf(stringType)).instantiate(listOf(intType))
        assertTrue(bound.positional.single().sameType(intType))
        assertTrue(bound.result.sameType(builtin("Map", stringType, intType.nullable())))
    }

    @Test
    fun callerParametersAreNotCapturedByGenericInstanceMethods() {
        // f<X, Y>(Box<X> box, Y Function(X) callback) invokes Box<T>.map<R>(R Function(T)).
        val x = node(TypeParameterType, "index" to 0)
        val y = node(TypeParameterType, "index" to 1)
        val t = node(TypeParameterType, "index" to 0)
        val r = node(TypeParameterType, "index" to 1)
        val parameter =
            node(TypeParameter, "name" to "R", "bound" to objectNullable, "default" to dynamicType, "variance" to 4)
        val fn = functionType(listOf(functionType(listOf(t), r)), r, params = listOf(parameter))
        val applied = fn.instantiate(listOf(y), listOf(x))
        val callback = applied.positional.single()
        assertSame(x, callback.positional.single())
        assertSame(y, callback.result)
        assertSame(y, applied.result)
    }

    @Test
    fun allVersion141TagsHaveIndependentWireFields() {
        val defined = Kind.entries.filter { it.tag >= 0 }
        assertEquals(defined.size, defined.map { it.tag }.toSet().size)
        assertEquals((2..163).toSet() - setOf(86, 88), defined.filterNot { it.constant }.map { it.tag }.toSet())
        assertEquals(18, defined.count { it.constant })
        for (k in Kind.entries) {
            assertEquals(k.fields.size, k.indexes.size)
            k.fields.forEach { it.embedded }
        }
        listOf(0, 127, 128, 16383, 16384, 0x3fffffff).forEach { v ->
            val output = Output().apply { u(v) }
            assertEquals(v, Input(output.toByteArray()).u())
        }
    }
}
