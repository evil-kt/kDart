package dev.evilkt.kdart.intellij

import com.google.gson.JsonParser
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.content.ContentFactory
import dev.evilkt.kmr.intellij.PreviewBackend
import dev.evilkt.kmr.intellij.PreviewEvents
import dev.evilkt.kmr.intellij.PreviewPanel
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.imageio.ImageIO

class FlutterPreview : ToolWindowFactory, DumbAware {
    override suspend fun isApplicableAsync(project: Project): Boolean {
        val root = DartProject.root(project) ?: return false
        return runCatching { DartProject(root).flutter }.getOrDefault(false)
    }

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val panel = createPanel(project)
        val content = ContentFactory.getInstance().createContent(panel, "", false)
        content.setDisposer(panel)
        toolWindow.contentManager.addContent(content)
    }

    fun createPanel(project: Project): PreviewPanel {
        val root = requireNotNull(DartProject.root(project))
        return PreviewPanel(root.name, { saveProject(root) }) {
            check(TrustedProjects.isProjectTrusted(project)) { "请先信任项目，再启动本地 kDart 编译器" }
            FlutterProcess(project, root)
        }
    }
}

private class FlutterProcess(private val project: Project, private val root: File) : PreviewBackend {
    private val pending = LinkedBlockingQueue<String>()
    private val stopped = AtomicBoolean()
    private val frames = AtomicReference<FlutterFrames?>()
    @Volatile private var process: Process? = null
    private val done = "stop"

    override fun request(command: String) {
        // Never lose a key or button release to a burst of pointer motion.
        if (stopped.get() || pending.size > 32 && command.startsWith("move ")) return
        pending.offer(command)
    }

    override fun run(events: PreviewEvents) {
        if (stopped.get()) return
        val target = DartProject(root)
        require(target.flutter) { "kFlutter Preview requires a Flutter project" }
        val command = target.command("preview")
        frames.set(FlutterFrames.attach(command, events))
        try {
            if (!stopped.get()) runEngine(command.start(), target, events)
        } finally {
            frames.getAndSet(null)?.close()
        }
    }

    private fun runEngine(child: Process, target: DartProject, events: PreviewEvents) {
        process = child
        if (stopped.get()) {
            child.destroy()
            return
        }
        val sender = ApplicationManager.getApplication().executeOnPooledThread {
            child.outputStream.bufferedWriter().use { input ->
                while (child.isAlive) {
                    val cmd = pending.poll(300, TimeUnit.MILLISECONDS) ?: continue
                    input.appendLine(cmd)
                    input.flush()
                    if (cmd == done) break
                }
            }
        }
        val log = ArrayDeque<String>()
        try {
            child.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    if (stopped.get()) continue
                    when {
                        line.startsWith("KFLUTTER_FRAME ") -> {
                            val bytes = Base64.getDecoder().decode(line.substringAfter(' '))
                            val image = ImageIO.read(ByteArrayInputStream(bytes)) ?: error("Invalid preview frame")
                            events.frame(image)
                        }
                        line.startsWith("KFLUTTER_PREVIEW ") -> {
                            val info = JsonParser.parseString(line.substringAfter(' ')).asJsonObject
                            when (info["event"].asString) {
                                "error" -> events.status(info["message"].asString, true)
                                "ready", "restart" -> {
                                    events.status("已连接 · ${target.root.name}")
                                    ApplicationManager.getApplication().executeOnPooledThread {
                                        if (!project.isDisposed && !stopped.get()) {
                                            try {
                                                project.getService(Projection::class.java).install(target)
                                            } catch (e: Exception) {
                                                events.status(e.message ?: e.toString(), true)
                                            }
                                        }
                                    }
                                }
                                "reload" -> events.status("已更新 · ${info["totalMs"].asInt} ms · 复用 ${info["reused"].asInt} 个实现")
                                "unchanged" -> events.status("已同步")
                            }
                        }
                        else -> {
                            if (log.size > 12) log.removeFirst()
                            log.addLast(line.take(500))
                            if (line.startsWith("Opening Kotlin")) events.status("编译项目并启动 Flutter…")
                            if (line.startsWith("Assembling Flutter")) events.status("准备 Flutter 资源…")
                        }
                    }
                }
            }
            if (!stopped.get()) check(child.waitFor() == 0) { log.joinToString("\n") }
        } finally {
            if (!child.isAlive) sender.cancel(true)
        }
    }

    override fun close() {
        if (!stopped.compareAndSet(false, true)) return
        pending.clear()
        pending.offer(done)
        // Release the listener even if the compiler is still shutting down.
        frames.getAndSet(null)?.close()
        val child = process ?: return
        if (!child.waitFor(4, TimeUnit.SECONDS)) child.destroy()
        if (!child.waitFor(10, TimeUnit.SECONDS)) child.destroyForcibly()
    }
}
