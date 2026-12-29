package dev.evilkt.kdart

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.evilkt.kmr.compiler.Contribution
import dev.evilkt.kmr.compiler.ModuleInput
import dev.evilkt.kmr.compiler.Platform
import dev.evilkt.kmr.compiler.Source

/** The analyzer resolves Dart aliases and gives each imported class a library identity. */
class DartPlatform : Platform {
    override val id = "kdart"

    override fun prepare(input: ModuleInput): Contribution {
        val libraries = dartLibraries(input)
        val seen = mutableSetOf<String>()
        val headers = libraries.map { library ->
            require(library.get("schema").asInt == 1) { "Unsupported Dart analyzer snapshot" }
            val name = identifier(library.get("library").asString)
            require(seen.add(name)) { "Duplicate Dart library $name" }
            val header = buildString {
                appendLine("package dart.`$name`")
                for (item in library["classes"].asJsonArray) {
                    val cls = item.asJsonObject
                    if (cls.has("opaque")) {
                        val parents =
                            cls.getAsJsonArray("supertypes").map { "`${identifier(it.asString)}`" }.toMutableList()
                        if (cls.name() == "Widget" && library.get("dsl")?.asString == "kflutter") {
                            parents.add("kflutter.Element")
                        }
                        val clause = if (parents.isEmpty()) "" else parents.joinToString(prefix = " : ")
                        appendLine("interface `${cls.name()}`$clause {")
                        cls.getAsJsonArray("fields")?.forEach {
                            val field = it.asJsonObject
                            appendLine("    val `${field.name()}`: ${field.type()}")
                        }
                        appendLine("}")
                        continue
                    }
                    val protocols = cls.getAsJsonArray("protocols")?.map { kotlinType(it.asJsonObject) }.orEmpty()
                    val suffix = if (protocols.isEmpty()) "" else protocols.joinToString(prefix = " : ")
                    val ctor = cls.getAsJsonObject("constructor")
                    // A binary class may have several nominal supertypes. Describe its
                    // interface to K2 and give its actual constructor a separate binding.
                    val binary = library.has("kernelUri")
                    val body = if (binary) "" else " = TODO()"
                    if (binary) appendLine("interface `${cls.name()}`${typeParameters(cls)}$suffix {")
                    else {
                        val declaration = if (ctor == null) " private constructor()" else "(" + parameters(ctor) + ")"
                        appendLine("class `${cls.name()}`$declaration$suffix {")
                    }
                    for (property in cls["fields"].asJsonArray) {
                        val field = property.asJsonObject
                        val keyword = if (field["writable"].asBoolean) "var" else "val"
                        val override =
                            if (field.get("override")?.asBoolean == true ||
                                field.name() == "value" && protocols.any { it.startsWith("kflutter.Value") })
                                "override "
                            else ""
                        appendLine("    $override$keyword `${field.name()}`: ${field.type()}$body")
                    }
                    cls.getAsJsonArray("methods")?.forEach { value ->
                        val fn = value.asJsonObject
                        val override = if (fn.get("override")?.asBoolean == true) "override " else ""
                        val params = parameters(fn)
                        appendLine(
                            "    ${override}fun ${typeParameters(fn, " ")}`${fn.name()}`($params): ${fn.type()}$body")
                    }
                    appendLine("}")
                    if (binary && ctor != null) {
                        appendLine(
                            "external fun ${typeParameters(cls, " ")}`${cls.name()}`(${parameters(ctor)}): ${ctor.type()}")
                    }
                }
                library.getAsJsonArray("properties")?.forEach { value ->
                    val prop = value.asJsonObject
                    val keyword = if (prop["writable"].asBoolean) "var" else "val"
                    appendLine("$keyword `${prop.name()}`: ${prop.type()} = TODO()")
                }
                for (item in library["functions"].asJsonArray) {
                    val fn = item.asJsonObject
                    val params = parameters(fn)
                    appendLine("external fun ${typeParameters(fn, " ")}`${fn.name()}`($params): ${fn.type()}")
                }
            }
            Source("bindings/$name.kt", header)
        }
        val stubs = dartSdkHeaders(input)
        if (libraries.none { it.get("dsl")?.asString == "kflutter" }) return Contribution(headers + stubs, projections = DartProjections)
        val dsl =
            flutterHeader(input)
        return Contribution(headers = headers + Source(DSL_HEADER, dsl) + stubs, projections = DartProjections)
    }

    private fun typeParameters(declaration: JsonObject, suffix: String = ""): String {
        val variables = declaration.getAsJsonArray("typeParameters") ?: return ""
        if (variables.size() == 0) return ""
        return variables.joinToString(prefix = "<", postfix = ">$suffix") { item ->
            val parameter = item.asJsonObject
            val bound = kotlinType(parameter.getAsJsonObject("bound"))
            val name = parameter.name()
            if (bound == "kotlin.Any?") name else "$name : $bound"
        }
    }

    private fun parameters(fn: JsonObject) =
        fn["parameters"].asJsonArray.joinToString { value ->
            val param = value.asJsonObject
            val prefix = if (param.has("vararg")) "vararg " else ""
            val default =
                if (param.get("optional")?.asBoolean == true && fn.get("override")?.asBoolean != true) " = TODO()" else ""
            "$prefix`${param.name()}`: ${param.type()}$default"
        }

    private fun JsonObject.name() = identifier(get("name").asString)

    private fun JsonObject.type() = kotlinType(getAsJsonObject("type"))

    private fun kotlinType(type: JsonObject): String {
        if (type.has("parameter")) {
            val name = identifier(type["parameter"].asString)
            return if (type["nullable"].asBoolean) "$name?" else name
        }
        if (type.has("notifier")) {
            val name = identifier(type["notifier"].asString)
            val argument =
                when (name) {
                    "ValueListenable",
                    "ValueNotifier" -> "<${kotlinType(type.getAsJsonObject("value"))}>"
                    "Listenable",
                    "ChangeNotifier" -> ""
                    else -> error("Unsupported Flutter notifier $name")
                }
            val result = "kflutter.$name$argument"
            return if (type["nullable"].asBoolean) "$result?" else result
        }
        if (type.has("list")) {
            val list = "kotlin.collections.List<${kotlinType(type.getAsJsonObject("list"))}>"
            return if (type["nullable"].asBoolean) "$list?" else list
        }
        if (type.has("returns")) {
            val args = type["parameters"].asJsonArray.joinToString { kotlinType(it.asJsonObject) }
            val result = kotlinType(type.getAsJsonObject("returns"))
            val callback = "($args) -> $result"
            return if (type["nullable"].asBoolean) "($callback)?" else callback
        }
        val name = identifier(type.get("name").asString)
        val library = identifier(type.get("library").asString)
        if (type.has("arguments")) {
            val args = type["arguments"].asJsonArray.joinToString { kotlinType(it.asJsonObject) }
            val owner =
                when {
                    library == "dart_core" && name in setOf("Map", "Set", "Iterable") -> "kotlin.collections.$name"
                    library == "dart_async" && name == "Future" -> "kdart.Future"
                    library != "dart_core" && library != "dart_async" -> "dart.`$library`.`$name`"
                    else -> error("Unsupported generic $library.$name")
                }
            return "$owner<$args>" + if (type["nullable"].asBoolean) "?" else ""
        }
        val mapped =
            if (library == "dart_core")
                when (name) {
                    "int" -> "kotlin.Long"
                    "Object" -> "kotlin.Any"
                    "Never" -> "kotlin.Nothing"
                    "num" -> "kotlin.Number"
                    "double" -> "kotlin.Double"
                    "String" -> "kotlin.String"
                    "bool" -> "kotlin.Boolean"
                    "void" -> "kotlin.Unit"
                    else -> error("Unsupported dart:core type $name")
                }
            else "dart.`$library`.`$name`"
        return if (type.get("nullable").asBoolean) "$mapped?" else mapped
    }

    private fun identifier(name: String): String {
        require(name.matches(Regex("[A-Za-z_][A-Za-z_0-9]*"))) { "Unsupported identifier '$name'" }
        return name
    }
}

internal const val DSL_HEADER = "bindings/kflutter-ui.kt"

internal fun dartLibraries(input: ModuleInput): List<JsonObject> =
    input.bindings.flatMap { source ->
        val data = JsonParser.parseString(source.text).asJsonObject
        if (data.has("libraries")) data.getAsJsonArray("libraries").map { it.asJsonObject } else listOf(data)
    }
