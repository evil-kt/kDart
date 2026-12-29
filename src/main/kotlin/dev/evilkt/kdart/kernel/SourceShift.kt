package dev.evilkt.kdart.kernel

import com.google.gson.JsonElement

/**
 * A preceding edit can translate an untouched declaration by a uniform number of UTF-16 code units. Check the entire
 * lowered tree, not just its source text: resolutions, inserted conversions and DSL transformations may differ.
 */
internal class SourceShift private constructor(val delta: Int, private val first: Int, private val last: Int) {
    private fun offset(value: Int) =
        when {
            value < 0 -> value
            value in first..last -> value + delta
            else -> null
        }

    private fun same(before: JsonElement?, after: JsonElement?, key: String = ""): Boolean {
        if (before == null || after == null) return before === after
        if (before.isJsonObject) {
            if (!after.isJsonObject) return false
            val a = before.asJsonObject
            val b = after.asJsonObject
            return a.keySet() == b.keySet() && a.entrySet().all { same(it.value, b[it.key], it.key) }
        }
        if (before.isJsonArray) {
            if (!after.isJsonArray) return false
            val a = before.asJsonArray
            val b = after.asJsonArray
            return a.size() == b.size() && (0 until a.size()).all { same(a[it], b[it], key) }
        }
        if (key in positions && before.isJsonPrimitive && before.asJsonPrimitive.isNumber)
            return after.isJsonPrimitive && after.asJsonPrimitive.isNumber && offset(before.asInt) == after.asInt
        if (before.isJsonPrimitive && before.asJsonPrimitive.isNumber)
            return after.isJsonPrimitive && after.asJsonPrimitive.isNumber && before.asString == after.asString
        return before == after
    }

    fun canMove(node: Node): Boolean {
        if (node.kind.constant) return true
        for (field in node.kind.fields) if (field.type == "o") {
            val value = node.data[field.index] as? Int ?: continue
            if (offset(value) == null) return false
        }
        var ok = true
        node.forEachChild { if (ok && !canMove(it)) ok = false }
        return ok
    }

    /** A cached member is owned by one declaration. Shared constants and back-references are never shifted. */
    fun move(node: Node) {
        if (node.kind.constant) return
        for (field in node.kind.fields) if (field.type == "o") {
            val value = node.data[field.index] as? Int ?: continue
            node.data[field.index] = requireNotNull(offset(value))
        }
        node.forEachChild(::move)
    }

    companion object {
        private val positions = setOf("at", "offset", "end", "parameters")

        fun between(previous: Json, current: Declaration): SourceShift? {
            val old = previous.child("locations").opt(current.key) ?: return null
            val delta = current.start - old.at
            if (delta == 0) return null
            val move = SourceShift(delta, old.at, old.number("end"))
            return move.takeIf {
                it.same(old, current.location) &&
                    it.same(previous.child("bodies").opt(current.key), current.implementation)
            }
        }
    }
}
