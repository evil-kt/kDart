package dev.evilkt.kdart.kernel

import java.io.ByteArrayOutputStream

/** Kernel strings use WTF-8. Preserve isolated UTF-16 surrogates, including in SDK constants. */
internal fun decodeString(data: ByteArray, start: Int, size: Int): String {
    if (size == 0) return ""
    val end = start + size
    var p = start
    while (p < end && data[p] != 0xed.toByte()) p++
    if (p == end) return String(data, start, size, Charsets.UTF_8)
    return buildString {
        var from = start
        while (p + 2 < end) {
            val second = data[p + 1].toInt() and 255
            if (data[p] == 0xed.toByte() && second in 0xa0..0xbf) {
                append(String(data, from, p - from, Charsets.UTF_8))
                append((0xd000 or ((second and 63) shl 6) or (data[p + 2].toInt() and 63)).toChar())
                p += 3
                from = p
            } else p++
        }
        append(String(data, from, end - from, Charsets.UTF_8))
    }
}

internal fun encodeString(value: String): ByteArray {
    var i = 0
    var start = 0
    var out: ByteArrayOutputStream? = null
    while (i < value.length) {
        val c = value[i++]
        if (!c.isSurrogate()) continue
        if (c.isHighSurrogate() && value.getOrNull(i)?.isLowSurrogate() == true) {
            i++
            continue
        }
        val buf = out ?: ByteArrayOutputStream().also { out = it }
        buf.write(value.substring(start, i - 1).encodeToByteArray())
        buf.write(0xed)
        buf.write(0x80 or ((c.code shr 6) and 63))
        buf.write(0x80 or (c.code and 63))
        start = i
    }
    val buf = out ?: return value.encodeToByteArray()
    buf.write(value.substring(start).encodeToByteArray())
    return buf.toByteArray()
}

internal open class Input(val data: ByteArray, var pos: Int = 0) {
    fun u8() = data[pos++].toInt() and 255

    fun u(): Int {
        val a = u8()
        return when {
            a < 128 -> a
            a < 192 -> ((a and 63) shl 8) or u8()
            else -> ((a and 63) shl 24) or (u8() shl 16) or (u8() shl 8) or u8()
        }
    }

    fun fixed() = (u8() shl 24) or (u8() shl 16) or (u8() shl 8) or u8()

    fun double(): Double {
        var bits = 0L
        repeat(8) { bits = bits or (u8().toLong() shl (8 * it)) }
        return Double.fromBits(bits)
    }

    fun count(): Int = u().also { require(it <= data.size - pos) { "Invalid list length $it at $pos" } }

    fun text(): String {
        val length = count()
        return decodeString(data, pos, length).also { pos += length }
    }
}

internal open class Output(capacity: Int = 32) : ByteArrayOutputStream(capacity) {
    val pos
        get() = size()

    fun u(value: Int) {
        require(value in 0..0x3fffffff) { "Invalid UInt30 $value" }
        when {
            value < 128 -> write(value)
            value < 16384 -> {
                write((value ushr 8) or 128)
                write(value)
            }
            else -> fixed(value or 0xc0000000.toInt())
        }
    }

    fun fixed(value: Int) {
        write(value ushr 24)
        write(value ushr 16)
        write(value ushr 8)
        write(value)
    }

    fun double(value: Double) {
        val bits = value.toRawBits()
        repeat(8) { write((bits ushr (8 * it)).toInt()) }
    }

    fun alignment(after: Int = 0) {
        while ((pos + after) % 8 != 0) write(0)
    }

    fun bytes(value: ByteArray) {
        u(value.size)
        write(value)
    }

    fun text(value: String) = bytes(encodeString(value))
}
