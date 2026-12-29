package dev.evilkt.kdart.intellij

import dev.evilkt.kmr.intellij.PreviewEvents
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.Channels
import kotlin.test.*

class FlutterFramesTest {
    private val output = mutableListOf<BufferedImage>()
    private val events = object : PreviewEvents {
        override fun frame(image: BufferedImage) { output.add(image) }
        override fun status(message: String, error: Boolean) = Unit
    }

    private fun header(width: Int) = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        .putInt(0x3146504b).putInt(width).putInt(320).array()

    private fun receive(bytes: ByteArray) {
        val chunks = object : ByteArrayInputStream(bytes) {
            override fun read(buffer: ByteArray, off: Int, len: Int) = super.read(buffer, off, minOf(103, len))
        }
        Channels.newChannel(chunks).use { readFrames(it, events) }
    }

    @Test fun handlesFragmentationAndResizeWithoutOverwritingPublishedFrames() {
        fun packet(w: Int, blue: Int) = header(w) + ByteArray(w * 320 * 4).apply {
            this[0] = blue.toByte()
            this[1] = 0x33
            this[2] = 0x22
            this[3] = -1
        }
        assertFailsWith<EOFException> { receive(packet(320, 68) + packet(320, 51) + packet(390, 102)) }
        assertEquals(listOf(320, 320, 390), output.map { it.width })
        assertEquals(listOf(0xff223344.toInt(), 0xff223333.toInt(), 0xff223366.toInt()), output.map { it.getRGB(0, 0) })
    }

    @Test fun rejectsOversizeOrTruncatedInput() {
        assertFailsWith<IOException> { receive(header(Int.MAX_VALUE)) }
        assertFailsWith<EOFException> { receive(header(320) + ByteArray(4096)) }
        assertTrue(output.isEmpty())
    }
}
