package dev.evilkt.kdart.intellij

import com.intellij.openapi.application.ApplicationManager
import dev.evilkt.kmr.intellij.PreviewEvents
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.io.EOFException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.ReadableByteChannel
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.util.concurrent.atomic.AtomicReference

/** A private, per-session connection. A full app restart connects a new engine to the same listener. */
internal class FlutterFrames private constructor(
    private val directory: Path,
    private val server: ServerSocketChannel
) : AutoCloseable {
    private val client = AtomicReference<SocketChannel?>()

    companion object {
        fun attach(command: ProcessBuilder, events: PreviewEvents): FlutterFrames? {
            // Older CLIs and hosts without a Unix socket can still use Inspector PNGs.
            command.environment().remove("KFLUTTER_PREVIEW_SOCKET")
            return try {
                open(command, events)
            } catch (_: IOException) {
                null
            } catch (_: UnsupportedOperationException) {
                null
            }
        }

        private fun open(command: ProcessBuilder, events: PreviewEvents): FlutterFrames {
            val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
            var directory: Path? = null
            try {
                // Keep the path short enough for sockaddr_un on macOS.
                directory = Files.createTempDirectory(Path.of("/tmp"), "kfp-",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
                val path = directory.resolve("frames")
                server.bind(UnixDomainSocketAddress.of(path))
                val stream = FlutterFrames(directory, server)
                ApplicationManager.getApplication().executeOnPooledThread { stream.receive(events) }
                command.environment()["KFLUTTER_PREVIEW_SOCKET"] = path.toString()
                return stream
            } catch (e: Exception) {
                server.close()
                directory?.let {
                    Files.deleteIfExists(it.resolve("frames"))
                    Files.deleteIfExists(it)
                }
                throw e
            }
        }
    }

    private fun receive(events: PreviewEvents) {
        while (server.isOpen) {
            try {
                server.accept().use { engine ->
                    client.set(engine)
                    if (!server.isOpen) return
                    readFrames(engine, events)
                }
            } catch (_: EOFException) {
                // A normal engine shutdown or restart can end in the middle of a frame.
            } catch (e: IOException) {
                if (server.isOpen) events.status("Flutter 帧传输中断 · ${e.message}", true)
            } finally {
                client.set(null)
            }
        }
    }

    override fun close() {
        server.close()
        client.getAndSet(null)?.close()
        Files.deleteIfExists(directory.resolve("frames"))
        Files.deleteIfExists(directory)
    }
}

internal fun readFrames(engine: ReadableByteChannel, events: PreviewEvents) {
    val header = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
    var pixels = ByteBuffer.allocate(0)
    fun read(buffer: ByteBuffer) {
        buffer.clear()
        while (buffer.hasRemaining()) if (engine.read(buffer) < 0) throw EOFException()
        buffer.flip()
    }
    while (true) {
        read(header)
        val magic = header.int
        val width = header.int
        val height = header.int
        if (magic != 0x3146504b || width !in 320..1920 || height !in 320..1440)
            throw IOException("Invalid KPF1 frame")
        val size = width * height * 4
        if (pixels.capacity() != size) pixels = ByteBuffer.allocateDirect(size).order(ByteOrder.LITTLE_ENDIAN)
        read(pixels)
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB_PRE)
        pixels.asIntBuffer().get((image.raster.dataBuffer as DataBufferInt).data)
        events.frame(image)
    }
}
