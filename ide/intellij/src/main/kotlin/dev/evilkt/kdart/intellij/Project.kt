package dev.evilkt.kdart.intellij

import com.google.gson.JsonParser
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.actionSystem.*
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.EditorNotificationPanel
import com.intellij.ui.EditorNotificationProvider
import com.intellij.ui.EditorNotifications
import dev.evilkt.kmr.intellij.KotlinWorkspace
import dev.evilkt.kmr.intellij.SourceOrigins
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.function.Function
import javax.swing.JComponent

internal fun File.json() = JsonParser.parseString(readText()).asJsonObject

class DartProject(val root: File) {
    val manifest = root.resolve("kdart.json")
    val config = manifest.json()
    val flutter = config.get("flutter")?.asBoolean == true
    val layout = config.get("layout")?.asString == "flutter"
    val source = if (layout) root.resolve("kotlin") else root
    private val name = config.get("name").asString.also {
        require(it.matches(Regex("[A-Za-z][A-Za-z0-9_-]*"))) { "Invalid kDart module name" }
    }
    val tools: File by lazy {
        val candidates = listOfNotNull(System.getProperty("kdart.home"), System.getenv("KDART_HOME")).map(::File) +
            generateSequence(root) { it.parentFile }.flatMap { listOf(it, it.resolve("kDart")) }.toList()
        requireNotNull(candidates.firstOrNull { it.resolve("kdart").isFile && it.resolve("tool/kernel_backend.py").isFile }) {
            "Set KDART_HOME or place kDart alongside this project."
        }.canonicalFile
    }
    private val workspace by lazy { KotlinWorkspace.analysisRoot(root, "kdart-$name") }
    private val target get() = if (flutter) "flutter" else "vm"
    private val editorOutput get() = workspace.resolve("kernel/$target")
    val output get() = if (editorOutput.resolve("kernel-report.json").isFile) editorOutput
        else if (layout) root.resolve("build/kdart-kernel/flutter") else tools.resolve("build/kernel/$name/$target")

    fun command(action: String): ProcessBuilder {
        val python = listOf("/opt/homebrew/bin/python3", "/usr/local/bin/python3").firstOrNull { File(it).canExecute() }
            ?: "python3"
        val args = mutableListOf(python, "-u", tools.resolve("kdart").path)
        if (flutter) args += "flutter"
        args += listOf(action, root.path, "--backend", "kernel")
        if (action == "preview") args += listOf("--embedded", "--timings") else args += "--incremental"
        if (System.getProperty("kdart.offline") == "true") args += "--offline"
        return ProcessBuilder(args).directory(tools).redirectErrorStream(true).apply {
            val env = environment()
            if (action == "check") env["KDART_IDE_CACHE"] = editorOutput.parent
            if (System.getProperty("os.name").startsWith("Mac"))
                env["PATH"] = env["PATH"].orEmpty() + ":/opt/homebrew/bin:/usr/local/bin"
        }
    }

    fun configure(project: Project) {
        val example = root.resolve("build/kdart-preview/macos/example/build/kdart-kernel/flutter")
        val launcher = flutter && !layout && example.resolve("kernel-report.json").isFile &&
            example.resolve("kernel-report.json").lastModified() > output.resolve("kernel-report.json").lastModified()
        val out = if (launcher) example else output
        val report = out.resolve("kernel-report.json").json()
        require(report.get("verified").asBoolean && report.get("direct").asBoolean)
        if (!launcher) {
            val key = java.security.MessageDigest.getInstance("SHA-256").digest(manifest.readBytes())
            require(java.util.HexFormat.of().formatHex(key) == report.get("manifestHash").asString) {
                "Project manifest changed. Run Sync kDart Project."
            }
        }
        val sources = config.getAsJsonArray("kotlin").map { it.asString }.toSet()
        val expected = if (launcher) sources + "KFlutterPreviewMain.kt" else sources
        require(report.getAsJsonArray("files").map { it.asString }.toSet() == expected) { "Run Sync kDart Project first" }
        val headers = listOf("sdk", "bindings").flatMap { folder ->
            out.resolve(folder).walkTopDown().filter { it.isFile && it.extension == "kt" }
                .map { it.relativeTo(out).invariantSeparatorsPath to it.readBytes() }.toList()
        }.toMap()
        require(headers.isNotEmpty() || config.getAsJsonArray("libraries")?.size() == 0) {
            "Missing Kotlin headers. Run Sync kDart Project."
        }
        val origins = dartOrigins(this, out)
        val generated = KotlinWorkspace.prepare(workspace, "kdart", headers)
        KotlinWorkspace.attach(project, "kDart-$name", source, generated)
        project.getService(SourceOrigins::class.java).publish(generated, origins, dartCalls(this, out),
            "kdart:" + root.canonicalPath)
    }

    companion object {
        fun root(project: Project): File? = project.basePath?.let(::File)?.takeIf { it.resolve("kdart.json").isFile }
    }
}

/** Import a verified local projection on open. Never run project commands at startup. */
class ImportOnOpen : ProjectActivity {
    override suspend fun execute(project: Project) {
        val root = DartProject.root(project) ?: return
        if (!TrustedProjects.isProjectTrusted(project)) return
        ApplicationManager.getApplication().executeOnPooledThread {
            if (!project.isDisposed) {
                try {
                    val target = DartProject(root)
                    if (target.output.resolve("kernel-report.json").isFile ||
                        root.resolve("build/kdart-preview/macos/example/build/kdart-kernel/flutter/kernel-report.json").isFile)
                        project.getService(Projection::class.java).install(target)
                } catch (e: Exception) {
                    com.intellij.openapi.diagnostic.Logger.getInstance(ImportOnOpen::class.java)
                        .info("Cached kDart declarations unavailable. Use Tools | Sync kDart Project.", e)
                }
            }
        }
    }
}

@Service(Service.Level.PROJECT)
class Projection(private val project: Project) {
    @Volatile var ready: Boolean = false
        private set

    @Synchronized fun install(target: DartProject) {
        if (!project.isDisposed) {
            target.configure(project)
            ready = true
            ApplicationManager.getApplication().invokeLater {
                if (!project.isDisposed) EditorNotifications.getInstance(project).updateAllNotifications()
            }
        }
    }
}

internal fun saveProject(root: File) {
    val manager = FileDocumentManager.getInstance()
    val projectPath = root.toPath()
    for (document in manager.unsavedDocuments) {
        val path = manager.getFile(document)?.takeIf { it.isInLocalFileSystem }?.toNioPath() ?: continue
        if (path.startsWith(projectPath)) manager.saveDocument(document)
    }
}

class SyncBanner : EditorNotificationProvider {
    override fun collectNotificationData(project: Project, file: VirtualFile): Function<in FileEditor, out JComponent?>? {
        if (file.extension != "kt" || DartProject.root(project) == null ||
            project.getService(Projection::class.java).ready) return null
        return Function { editor ->
            EditorNotificationPanel(editor).apply {
                setText("同步 kDart 声明以启用 Kotlin 类型推断、补全和跳转")
                createActionLabel("同步项目", "KDart.Sync")
            }
        }
    }
}

class SyncAction : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project?.let(DartProject::root) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val root = DartProject.root(project) ?: return
        if (!TrustedProjects.isProjectTrusted(project)) {
            Messages.showErrorDialog(project, "Trust the project before running kDart.", "kDart")
            return
        }
        saveProject(root)
        object : Task.Backgroundable(project, "Sync kDart Project", true) {
            override fun run(indicator: ProgressIndicator) {
                val target = DartProject(root)
                val process = target.command("check").start()
                try {
                    val output = java.util.concurrent.CompletableFuture.supplyAsync {
                        process.inputStream.bufferedReader().use { it.readText() }
                    }
                    while (!process.waitFor(200, TimeUnit.MILLISECONDS)) indicator.checkCanceled()
                    val result = output.get(5, TimeUnit.SECONDS)
                    check(process.exitValue() == 0) { result.takeLast(2400) }
                    indicator.checkCanceled()
                    project.getService(Projection::class.java).install(target)
                } finally {
                    if (process.isAlive) process.destroy()
                }
            }
            override fun onThrowable(error: Throwable) {
                if (!project.isDisposed) Messages.showErrorDialog(project, error.message, "kDart")
            }
        }.queue()
    }
}
