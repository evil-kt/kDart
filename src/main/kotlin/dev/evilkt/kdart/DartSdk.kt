package dev.evilkt.kdart

import com.google.gson.JsonParser
import dev.evilkt.kmr.compiler.ModuleInput
import dev.evilkt.kmr.compiler.Source

/** Native declarations are project inputs derived from the resolved Dart libraries. */
internal fun dartSdkHeaders(input: ModuleInput): List<Source> {
    val json = input.bindings.map { JsonParser.parseString(it.text).asJsonObject }
    val headers = json.flatMap { it["generated"]?.asJsonArray?.toList().orEmpty() }.map { item ->
        val entry = item.asJsonObject
        val pkg = entry["package"].asString
        val uri = entry["uri"].asString
        require(pkg.matches(Regex("[a-zA-Z0-9_.]+")) && uri.matches(Regex("[a-zA-Z0-9_./:]+")))
        val views = entry.contentTypes()
        val body = buildString {
            var template = entry["body"].asString
            for (view in views) {
                val marker = "/*content:" + view.id.substringAfterLast('.') + "*/"
                check(marker in template) { "Missing declaration for " + view.id }
                template = template.replace(marker, view.header())
            }
            appendLine(template)
            for (view in views) append(view.scopeHeader())
        }
        Source("sdk/$pkg.kt", "@file:kdart.DartApi(\"$uri\")\npackage $pkg\n\n$body\n")
    }
    if (headers.isEmpty() && json.none { it["sdk"]?.asBoolean == true }) return emptyList()
    val builtins = requireNotNull(DartPlatform::class.java.getResourceAsStream("/kdart/Interop.kt"))
    val async = json.mapNotNull { it["asyncMembers"]?.asString }.joinToString("\n    ")
    val intrinsic = builtins.bufferedReader().use { it.readText() }.replace("// DART_ASYNC_MEMBERS", async)
    return headers + Source("sdk/Interop.kt", intrinsic)
}

internal fun flutterHeader(input: ModuleInput): String {
    val dsl = requireNotNull(DartPlatform::class.java.getResourceAsStream("/kflutter/Ui.kt"))
        .bufferedReader().use { it.readText() }
    val imports = input.bindings.flatMap { JsonParser.parseString(it.text).asJsonObject["dslImports"]?.asJsonArray?.toList().orEmpty() }
    return if (imports.isEmpty()) dsl else dsl.replace("import dart.kflutter.*", imports.joinToString("\n") { "import ${it.asString}" })
}

internal fun dartUnitFile(unit: String) = if (unit == "main") "main.dart" else "$unit.g.dart"

internal fun dartUnits(input: ModuleInput): Map<String, List<String>> {
    val units = linkedMapOf<String, List<String>>()
    for (source in input.bindings) {
        val config = JsonParser.parseString(source.text).asJsonObject["units"]?.asJsonObject ?: continue
        for ((name, value) in config.entrySet()) {
            require(
                name.matches(Regex("[a-z][a-z0-9_]*")) &&
                    name != "kotlin" &&
                    name !in units &&
                    value.isJsonArray &&
                    value.asJsonArray.size() > 0) {
                    "Invalid or empty Dart library $name"
                }
            units[name] = value.asJsonArray.map { it.asString }
        }
    }
    val names = units.values.flatten()
    require(names.size == names.toSet().size && names.all { name -> input.sources.any { it.path == name } }) {
        "A source may belong to only one generated Dart library"
    }
    return units
}
