package dev.evilkt.kdart

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.evilkt.kmr.compiler.*
import dev.evilkt.kmr.type.*

/** The defining Dart library, not a facade, owns the declaration. Part URIs are locations. */
internal object DartProjections : ProjectionProvider {
    private data class Slot(val path: String, val owner: String?, val name: String, val kind: String)
    private data class Fact(val library: String, val json: JsonObject)
    private fun JsonObject.text(key: String) = get(key)?.takeIf { it.isJsonPrimitive }?.asString
    private fun JsonObject.items(key: String) = getAsJsonArray(key)?.map { it.asJsonObject }.orEmpty()
    val codec = PayloadCodec("dart.member", 1) { fields -> fields.getValue("kind") }

    override fun project(input: ModuleInput, headers: List<Source>, result: FrontendResult): ExternalSnapshot {
        val slots = mutableMapOf<Slot, MutableSet<Fact>>()
        fun add(path: String, namespace: String, item: JsonObject, owner: String?, kind: String, name: String? = item.text("name")) {
            if (name == null) return
            val library = item.text("kernelUri") ?: item.text("libraryUri") ?: namespace
            slots.getOrPut(Slot(path, owner, name, kind)) { linkedSetOf() } += Fact(library, item)
        }
        for (lib in dartLibraries(input)) {
            val alias = lib.get("library").asString
            val path = "bindings/$alias.kt"
            val library = lib.text("kernelUri") ?: lib.text("uri") ?: alias
            for (cls in lib.items("classes")) {
                add(path, library, cls, null, "class")
                val name = cls.text("name") ?: continue
                cls.getAsJsonObject("constructor")?.let { add(path, library, it, null, "factory", name) }
                for (field in cls.items("fields")) add(path, library, field, name, "property")
                for (method in cls.items("methods")) add(path, library, method, name, "function")
            }
            for (item in lib.items("functions")) add(path, library, item, null, "function")
            for (item in lib.items("properties")) add(path, library, item, null, "property")
        }
        for (source in input.bindings) {
            for (group in JsonParser.parseString(source.text).asJsonObject.items("generated")) {
                for (item in group.items("origins")) {
                    add("sdk/${group.text("package")}.kt", group.get("uri").asString, item, item.text("owner"),
                        item.text("kind") ?: "generated")
                }
            }
        }
        val entries = mutableListOf<ExternalBinding>()
        result.forEachHeader(headers) { file, owners, item, span ->
            val kind = when (item) {
                is ClassDeclaration -> "class"
                is PropertyDeclaration -> "property"
                else -> "function"
            }
            val key = Slot(file.path, owners.lastOrNull(), item.name, kind)
            val facts = slots[key] ?: (if (kind == "function") slots[key.copy(kind = "factory")] else null)
                ?: slots[key.copy(kind = "generated")]
            val fact = facts?.singleOrNull() ?: return@forEachHeader
            val data = fact.json
            val target = data.text("target") ?: item.name
            val name = target.substringAfterLast('.')
            val location = data.text("source")?.let { source ->
                data.text("offset")?.toIntOrNull()?.takeIf { it >= 0 }?.let { Span(source, it, it + name.length) }
            }
            val role = if (kind == "function" && (key.copy(kind = "factory") in slots ||
                key.copy(kind = "class") in slots)) "factory" else kind
            val native = LinkName(input.name, fact.library, owners, role, target)
            val id = BindingId(ExternalId(input.target, input.environment.variant, native), item.name)
            entries += ExternalBinding(id, item.name, span, DeclarationOrigin(name, location),
                codec.payload(mapOf("kind" to role, "target" to target)),
                item is PropertyDeclaration && item.writeType != null)
        }
        return ExternalSnapshot.link(result, entries)
    }
}
