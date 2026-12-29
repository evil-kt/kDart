package dev.evilkt.kdart.intellij

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindowManager
import dev.evilkt.kmr.intellij.PreviewPanel
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

internal fun checkPreview(project: Project, root: File) {
    val app = ApplicationManager.getApplication()
    val report = System.getProperty("kdart.probe.report")
    lateinit var panel: PreviewPanel
    app.invokeAndWait {
        val manager = ToolWindowManager.getInstance(project)
        val host = manager.getToolWindow("kFlutter Preview")
        println("TOOL WINDOW " + (host?.javaClass?.name ?: "headless"))
        if (java.lang.Boolean.getBoolean("kdart.probe.gui")) checkNotNull(host) { "No registered tool window" }
        if (host == null) panel = FlutterPreview().createPanel(project)
        else {
            manager.getToolWindow("Project")?.hide()
            host.show()
            val cm = host.contentManager
            panel = cm.getContent(0)!!.component as PreviewPanel
        }
        if (host == null) panel.setSize(510, 920)
        panel.doLayout()
        panel.start()
    }
    fun awaitFrame(before: BufferedImage? = null): BufferedImage {
        val end = System.nanoTime() + 170_000_000_000L
        var state = ""
        while (System.nanoTime() < end) {
            val current = panel.currentImage
            if (current != null && (if (before == null) panel.message.startsWith("已连接") else current !== before && panel.message.startsWith("已更新"))) return current
            if (panel.message != state) {
                state = panel.message
                println("PREVIEW $state")
            }
            Thread.sleep(150)
        }
        error("No frame. $state")
    }
    try {
        val first = awaitFrame()
        println("FRAME ${first.width} x ${first.height}")
        ImageIO.write(first, "png", File("$report-before.png"))
        val file = root.resolve("kotlin/Connect.kt")
        val source = file.readText()
        val edit = source.replace("\"登录 Legado Web\"", "\"IDE 内热重载\"")
        require(source != edit)
        val vf = com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByIoFile(file)!!
        app.invokeAndWait {
            val manager = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance()
            val doc = requireNotNull(manager.getDocument(vf))
            if (!app.isHeadlessEnvironment) {
                val editor = project.getService(com.intellij.openapi.fileEditor.FileEditorManager::class.java).openTextEditor(
                    com.intellij.openapi.fileEditor.OpenFileDescriptor(project, vf, source.indexOf("登录 Legado Web")), true)
                editor?.settings?.isUseSoftWraps = true
                editor?.scrollingModel?.scrollHorizontally(0)
            }
            com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project, Runnable {
                val offset = source.indexOf("登录 Legado Web")
                doc.replaceString(offset, offset + "登录 Legado Web".length, "IDE 内热重载")
            })
            com.intellij.psi.PsiDocumentManager.getInstance(project).commitDocument(doc)
            check(doc.text == edit)
            manager.saveDocument(doc)
        }
        val next = awaitFrame(first)
        ImageIO.write(next, "png", File("$report-after.png"))
        check(first.width == next.width && first.height == next.height)
        val changed = (0 until first.width).sumOf { x ->
            (0 until first.height).count { y -> first.getRGB(x,y) != next.getRGB(x,y) }
        }
        check(changed > 100)
        println("PREVIEW ${panel.message}, $changed pixels changed")
        app.invokeAndWait {
            if (!app.isHeadlessEnvironment) {
                val windows = com.intellij.openapi.wm.WindowManager.getInstance()
                windows.getIdeFrame(project)?.balloonLayout?.closeAll()
                ToolWindowManager.getInstance(project).getToolWindow("kFlutter Preview")?.activate(null, true)
            }
            val image = BufferedImage(panel.width, panel.height, BufferedImage.TYPE_INT_RGB)
            panel.doLayout()
            panel.components.filterIsInstance<java.awt.Container>().forEach { it.doLayout() }
            val g = image.createGraphics()
            panel.printAll(g)
            g.dispose()
            ImageIO.write(image, "png", File("$report-panel.png"))
            if (!app.isHeadlessEnvironment) {
                val rootPane = javax.swing.SwingUtilities.getRootPane(panel)
                check(rootPane != null && panel.isShowing) { "Tool window is not attached to the IDE" }
                val full = BufferedImage(rootPane.width, rootPane.height, BufferedImage.TYPE_INT_RGB)
                val painter = full.createGraphics()
                rootPane.printAll(painter)
                painter.dispose()
                ImageIO.write(full, "png", File("$report-ide.png"))
            }
        }
        checkInteraction(panel, report)
    } finally {
        val old = panel.currentImage
        app.invokeAndWait { panel.stop() }
        val until = System.nanoTime() + 18_000_000_000L
        val base = root.resolve("build/kdart-preview/macos")
        fun active() = base.listFiles().orEmpty().any { it.extension == "app" }
        while ((active() || panel.message == "停止中…") && System.nanoTime() < until) Thread.sleep(100)
        app.invokeAndWait { Disposer.dispose(panel) }
        check(!active() && panel.message != "停止中…" && (old == null || panel.currentImage == null))
        println("PASS preview shutdown")
    }
}
