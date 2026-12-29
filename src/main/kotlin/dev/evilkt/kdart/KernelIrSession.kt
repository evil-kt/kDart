package dev.evilkt.kdart

import dev.evilkt.kmr.jvm.KotlinSourceSession
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.evilkt.kmr.compiler.Span
import java.io.File
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtNamedDeclaration

/**
 * Retain unaffected per-file lowerings and their body dependencies. KernelPlan still
 * joins every symbol and reference, using the current source coordinates and ABI.
 */
internal class KernelIrSession : AutoCloseable {
    val psi = KotlinSourceSession()
    private data class Lowered(val file: IrFile, val inputs: Map<Span, String?>, val types: Map<String, IrSymbol>)
    private val files = mutableMapOf<String, Lowered>()
    private val gson = Gson()
    private class Payload(val slots: IrNode, val text: String, val tree: JsonObject)
    private var bodies = emptyMap<String, Payload>()
    private var layout: IrProgram? = null
    private var header = JsonObject()
    private val headers = mutableMapOf<String, Pair<String, KtFile>>()
    private val declarations = mutableMapOf<String, Pair<KtFile, Map<Span, KtNamedDeclaration>>>()

    fun header(path: String, text: String): KtFile {
        headers[path]?.takeIf { it.first == text }?.let { return it.second }
        return psi.factory.createFile(path, text).also { headers[path] = text to it }
    }

    fun declarations(file: KtFile, collect: () -> Map<Span, KtNamedDeclaration>): Map<Span, KtNamedDeclaration> {
        declarations[file.name]?.takeIf { it.first === file }?.let { return it.second }
        return collect().also { declarations[file.name] = file to it }
    }

    fun reusable(
        path: String, clean: Set<String>, types: MutableMap<String, IrSymbol>,
        declarations: Map<Span, KtNamedDeclaration>, bodyOnly: Boolean
    ): IrFile? {
        val cached = files[path]?.takeIf { path in clean } ?: return null
        for ((span, text) in cached.inputs) {
            if (span.path !in clean && (!bodyOnly || text == null || declarations[span]?.text != text)) return null
        }
        types.putAll(cached.types)
        return cached.file
    }

    fun store(
        file: IrFile, inputs: Set<Span>, types: Map<String, IrSymbol>, declarations: Map<Span, KtNamedDeclaration>
    ) {
        val inspected = inputs.filterNot { it.path == file.path }.associateWith { declarations[it]?.text }
        files[file.path] = Lowered(file, inspected, types.toMap())
    }

    /**
     * Share immutable body trees with the linker. Preserve the ordinary Gson wire
     * format, including escaping, number spelling, null elision and iteration order.
     */
    fun write(program: IrProgram, dir: File, schedule: (() -> Unit) -> Unit): JsonObject {
        val schema = program.copy(bodies = emptyMap())
        val last = layout
        if (schema != last || schema.dependencies.toList() != last.dependencies.toList() ||
            schema.locations.keys.toList() != last.locations.keys.toList() ||
            schema.types.keys.toList() != last.types.keys.toList()) {
            header = gson.toJsonTree(schema).asJsonObject
            layout = schema
        }
        val data = JsonObject()
        val implementations = JsonObject()
        for ((name, node) in header.entrySet()) data.add(name, if (name == "bodies") implementations else node)
        bodies = program.bodies.mapValues { (key, slots) ->
            val existing = bodies[key]
            if (existing != null && existing.slots.keys.toList() == slots.keys.toList() &&
                slots.all { (name, value) -> existing.slots[name] === value }) existing
            else {
                val text = gson.toJson(slots)
                Payload(slots, text, JsonParser.parseString(text).asJsonObject)
            }
        }
        for ((key, body) in bodies) implementations.add(key, body.tree)
        val payload = bodies
        schedule { serialize(dir, data, payload) }
        return data
    }

    private fun serialize(dir: File, data: JsonObject, payload: Map<String, Payload>) {
        dir.resolve("kernel.json").bufferedWriter().use { file ->
            val output = gson.newJsonWriter(file)
            output.beginObject()
            for ((name, node) in data.entrySet()) {
                output.name(name)
                if (name != "bodies") gson.toJson(node, output)
                else {
                    output.beginObject()
                    for ((key, body) in payload) output.name(key).jsonValue(body.text)
                    output.endObject()
                }
            }
            output.endObject()
            output.flush()
            file.append('\n')
        }
        // The driver audits declaration coverage without reparsing implementation trees.
        dir.resolve("kernel-index.json").writeText(gson.toJson(mapOf("files" to data["files"])))
    }

    override fun close() = psi.close()
}
