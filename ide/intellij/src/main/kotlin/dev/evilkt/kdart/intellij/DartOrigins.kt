package dev.evilkt.kdart.intellij

import com.google.gson.JsonObject
import dev.evilkt.kmr.intellij.IncomingReference
import dev.evilkt.kmr.intellij.SourceOrigin
import dev.evilkt.kmr.intellij.Span
import java.io.File

private fun JsonObject.items(key: String) = getAsJsonArray(key)?.map { it.asJsonObject }.orEmpty()
private fun JsonObject.string(key: String) = get(key)?.takeIf { it.isJsonPrimitive }?.asString

/** A header may contain a class and its top-level factory under the same name. */
internal fun dartOrigins(target: DartProject, out: File): List<SourceOrigin> {
    val packages = mutableMapOf<String, File>()
    val config = listOf(out.resolve(".kdart-cache/package_config.json"), target.root.resolve(".dart_tool/package_config.json"))
        .firstOrNull { it.isFile }
    if (config != null) for (pkg in config.json().items("packages")) {
        val uri = config.toURI().resolve(pkg.string("rootUri") ?: continue)
        if (uri.scheme == "file" && uri.host == null) {
            packages[pkg.get("name").asString] = File(uri).resolve(pkg.string("packageUri") ?: "lib/")
        }
    }
    fun locate(path: String): File? {
        val base: File
        val relative: String
        if (path.startsWith("package:")) {
            val key = path.removePrefix("package:").substringBefore('/')
            base = packages[key] ?: return null
            relative = path.substringAfter('/', "")
        } else {
            relative = path
            base = if (path in setOf("kflutter.dart", "kstate.dart")) target.tools.resolve("flutter/lib")
                else if (target.layout) target.root.resolve("lib") else target.root
        }
        if (!relative.endsWith(".dart") || relative.split('/').any { it == ".." || it.isBlank() }) return null
        val file = base.resolve(relative).canonicalFile
        return file.takeIf { it.isFile && it.toPath().startsWith(base.canonicalFile.toPath()) }
    }
    val facts = out.resolve("analyzer.json").json()
    val automatic = facts.items("generated").associateBy { "sdk/${it.string("package")}.kt" }
    val libraries = facts.items("libraries")
        .associateBy { "bindings/${it.string("library")}.kt" }
    val report = out.resolve("fir.json").json()
    val external = report.getAsJsonObject("external")
    // Prefer identities produced during analysis. The old path remains useful for
    // SDK members without an address and previously published components.
    val resolved = if (external?.get("format")?.asInt == 1) external.items("bindings").mapNotNull { entry ->
        val payload = entry.getAsJsonObject("payload")
        if (payload.string("kind") != "dart.member" || payload["version"].asInt != 1) return@mapNotNull null
        val site = entry.getAsJsonObject("header")
        val origin = entry.getAsJsonObject("origin")
        val where = origin.getAsJsonObject("location") ?: return@mapNotNull null
        val file = locate(where.string("path") ?: return@mapNotNull null) ?: return@mapNotNull null
        SourceOrigin(Span(site["path"].asString, site["start"].asInt, site["end"].asInt),
            file, where["start"].asInt, origin["spelling"].asString)
    } else emptyList()
    val items = report.items("declarations") +
        com.google.gson.JsonParser.parseString(out.resolve("bindings/members.json").readText()).asJsonArray
            .map { it.asJsonObject }
    val legacy = items.mapNotNull { item ->
        val origin = item.getAsJsonObject("origin") ?: return@mapNotNull null
        val path = origin.string("path") ?: return@mapNotNull null
        val library = libraries[path]
        val owner = item.string("owner")
        val name = item.string("name")
        val symbol = (if (library == null) {
            automatic[path]?.items("origins")?.singleOrNull {
                it.string("name") == name && it.string("owner") == owner
            }
        } else if (owner == null) {
            val kinds = if (item.has("type")) listOf("functions", "properties") else listOf("classes")
            kinds.flatMap { library.items(it) }.firstOrNull { it.string("name") == name }
        } else {
            val type = library.items("classes").firstOrNull { it.string("name") == owner } ?: return@mapNotNull null
            (type.items("fields") + type.items("methods")).firstOrNull { it.string("name") == name }
        }) ?: return@mapNotNull null
        val source = locate(symbol.string("source") ?: return@mapNotNull null) ?: return@mapNotNull null
        val offset = symbol.string("offset")?.toIntOrNull()?.takeIf { it >= 0 } ?: return@mapNotNull null
        val token = (symbol.string("target") ?: name)?.substringAfterLast('.') ?: return@mapNotNull null
        SourceOrigin(Span(path, origin["start"].asInt, origin["end"].asInt), source, offset, token)
    }
    val mapped = resolved.mapTo(hashSetOf()) { it.declaration }
    return resolved + legacy.filter { it.declaration !in mapped }
}

/** Dart callers are resolved by the compiler. Only accept exact, in-project links. */
internal fun dartCalls(target: DartProject, out: File): List<IncomingReference> {
    val links = out.resolve("links.json")
    if (!links.isFile) return emptyList()
    val base = if (target.layout) target.root.resolve("lib") else target.root
    val inputs = target.config.getAsJsonArray("kotlin").map { it.asString }.toSet()
    return com.google.gson.JsonParser.parseString(links.readText()).asJsonArray.mapNotNull {
        val link = it.asJsonObject
        val call = link.getAsJsonObject("use")
        val decl = link.getAsJsonObject("target")
        val path = call.string("path") ?: return@mapNotNull null
        val kotlin = decl.string("path") ?: return@mapNotNull null
        if (!path.endsWith(".dart") || kotlin !in inputs) return@mapNotNull null
        val file = base.resolve(path).canonicalFile
        val source = target.source.resolve(kotlin).canonicalFile
        if (!file.isFile || !file.toPath().startsWith(target.root.canonicalFile.toPath()) ||
            !source.toPath().startsWith(target.source.canonicalFile.toPath())) return@mapNotNull null
        IncomingReference(file, call["start"].asInt, source,
            dev.evilkt.kmr.intellij.Span(kotlin, decl["start"].asInt, decl["end"].asInt), link["name"].asString,
            link.string("declarationName") ?: link["name"].asString)
    }
}
