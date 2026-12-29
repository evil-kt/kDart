package dev.evilkt.kdart

import com.google.gson.JsonObject

/** Invocation format comes from the resolved declaration, never the spelling at the call site. */
internal class DartCall(private val library: String, function: JsonObject) {
    val name = (function["target"] ?: function["name"]).asString
    private val kind = function["kind"]?.asString ?: "function"
    private val parameters = function.getAsJsonArray("parameters").map { it.asJsonObject }

    init {
        require(name.matches(Regex("""[a-zA-Z_]\w*(\.[a-zA-Z_]\w*)?"""))) { "Invalid Dart call target $name" }
    }

    fun emit(arguments: List<Pair<String?, String>>): String {
        val qualified = "$library.$name"
        return when (kind) {
            "constant" -> {
                require(arguments.isEmpty())
                qualified
            }
            "list" -> "<$qualified>[${arguments.joinToString { it.second }}]"
            "function", "constructor" -> {
                val supplied = arguments.mapIndexed { index, (label, value) ->
                    val parameter = if (label == null) parameters[index]
                        else parameters.single { it["name"].asString == label }
                    if (parameter["named"]?.asBoolean == true) {
                        "${parameter["name"].asString}: $value"
                    } else {
                        require(parameters[index] == parameter) { "Reordered positional argument in $name" }
                        value
                    }
                }
                "$qualified(${supplied.joinToString()})"
            }
            else -> error("Unsupported invocation kind $kind")
        }
    }
}
