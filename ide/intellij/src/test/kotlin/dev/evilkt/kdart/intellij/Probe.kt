@file:OptIn(org.jetbrains.kotlin.analysis.api.KaExperimentalApi::class)
package dev.evilkt.kdart.intellij

import com.intellij.codeInsight.completion.*
import com.intellij.ide.impl.OpenProjectTask
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModernApplicationStarter
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.ex.ProjectManagerEx
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiManager
import java.io.File
import kotlin.system.exitProcess
import org.jetbrains.kotlin.analysis.api.analyze
import org.jetbrains.kotlin.analysis.api.components.KaDiagnosticCheckerFilter
import org.jetbrains.kotlin.analysis.api.diagnostics.KaSeverity
import org.jetbrains.kotlin.analysis.api.renderer.types.impl.KaTypeRendererForSource
import org.jetbrains.kotlin.psi.*
import org.jetbrains.kotlin.types.Variance

// Sync and VFS refreshes may start another indexing pass after the initial
// wait. Acquire the read lock and check smart mode as one operation.
private fun <T> smartRead(project: com.intellij.openapi.project.Project, action: () -> T): T =
    DumbService.getInstance(project).runReadActionInSmartMode(com.intellij.openapi.util.Computable { action() })

class Probe : ModernApplicationStarter() {
    override val isHeadless: Boolean get() = !java.lang.Boolean.getBoolean("kdart.probe.gui")
    override suspend fun start(args: List<String>) {
        try {
            val root = File(args.last())
            val box = File(System.getProperty("idea.config.path")).canonicalFile.parentFile
            require(box.name.startsWith("kdart-ide-") && root.canonicalFile == box.resolve("FlLegado"))
            if (!isHeadless && System.getProperty("idea.vendor.name") == "Google") {
                // This isolated fixture needs no Google services or user credentials.
                val info = com.intellij.openapi.application.ApplicationInfo.getInstance()
                com.intellij.ide.util.PropertiesComponent.getInstance().setValue(
                    "com.google.gct.login2.ui.StartupSignInDialog.shownVersion", "${info.majorVersion}.${info.minorVersion}")
            }
            println("OPEN $root")
            // Only our generated project beside this disposable test profile.
            com.intellij.ide.trustedProjects.TrustedProjects.setProjectTrusted(root.toPath(), true)
            if (!isHeadless) {
                val jdk = com.intellij.openapi.projectRoots.JavaSdk.getInstance().createJdk(
                    "Test JDK 21", requireNotNull(System.getenv("JAVA_HOME")), false)
                ApplicationManager.getApplication().invokeAndWait {
                    com.intellij.openapi.application.WriteAction.run<RuntimeException> {
                        com.intellij.openapi.projectRoots.ProjectJdkTable.getInstance().addJdk(jdk)
                    }
                }
            }
            val project = requireNotNull(ProjectManagerEx.getInstanceEx().openProjectAsync(root.toPath(),
                OpenProjectTask.build().asNewProject()))
            println("PROJECT OK")
            println("TRUST " + com.intellij.ide.trustedProjects.TrustedProjects.isProjectTrusted(project))
            val fresh = java.lang.Boolean.getBoolean("kdart.probe.fresh")
            if (fresh) {
                val action = com.intellij.openapi.actionSystem.ActionManager.getInstance().getAction("KDart.Sync")
                ApplicationManager.getApplication().invokeAndWait {
                    val context = com.intellij.openapi.actionSystem.impl.SimpleDataContext.getProjectContext(project)
                    action.actionPerformed(com.intellij.openapi.actionSystem.AnActionEvent.createFromAnAction(
                        action, null, "kDartProbe", context))
                }
            }
            if (isHeadless && !fresh) project.getService(Projection::class.java).install(DartProject(root))
            else {
                val timeout = System.nanoTime() + (if (fresh) 150 else 40) * 1_000_000_000L
                while (!project.getService(Projection::class.java).ready && System.nanoTime() < timeout) Thread.sleep(100)
                check(project.getService(Projection::class.java).ready) { "Automatic import did not register roots" }
            }
            println("ROOTS OK · " + if (fresh) "from Sync action" else "verified cache")
            DumbService.getInstance(project).waitForSmartMode()
            if (root.resolve("Shelf.kt").isFile) {
                checkShelf(project, root)
                checkEnvironments(project, box)
                root.resolve("verified").writeText("shelf alias, Kotlin -> Dart -> Kotlin")
                exitProcess(0)
            }
            val vf = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(root.resolve("kotlin/ReadingRules.kt"))!!
            fun recentType() = smartRead(project) {
                val psi = PsiManager.getInstance(project).findFile(vf) as KtFile
                val fn = psi.declarations.filterIsInstance<KtNamedFunction>().single { it.name == "recentBooks" }
                analyze(fn) { fn.returnType.render(KaTypeRendererForSource.WITH_QUALIFIED_NAMES, Variance.INVARIANT) }
            }
            val result = recentType()
            println("RESULT $result")
            check("Book" in result && "List" in result && "ERROR" !in result)
            val manager = FileDocumentManager.getInstance()
            val draft = smartRead(project) {
                requireNotNull(manager.getDocument(vf))
            }
            val saved = draft.text
            fun replace(text: String) {
                ApplicationManager.getApplication().invokeAndWait {
                    com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project, Runnable {
                        draft.setText(text)
                    })
                    com.intellij.psi.PsiDocumentManager.getInstance(project).commitDocument(draft)
                }
            }
            replace(saved.replace("books.take(5)", "books.first()"))
            val overlay = recentType()
            println("UNSAVED $overlay")
            check(overlay == "fllegado.Book" && root.resolve("kotlin/ReadingRules.kt").readText() == saved)
            replace(saved)
            fun file(name: String) = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(root.resolve("kotlin/$name.kt"))!!
            val app = ApplicationManager.getApplication()
            val kotlin = root.resolve("kotlin").listFiles()!!.filter { it.extension == "kt" }.map { file(it.nameWithoutExtension) }
            check(kotlin.size == 35)
            val errors = smartRead(project) {
                kotlin.flatMap { virtual ->
                    val kt = PsiManager.getInstance(project).findFile(virtual) as KtFile
                    analyze(kt) {
                        kt.collectDiagnostics(KaDiagnosticCheckerFilter.ONLY_COMMON_CHECKERS)
                            .filter { it.severity == KaSeverity.ERROR }.map { kt.name + " " + it.defaultMessage }
                    }
                }
            }
            println("ERRORS " + errors.size + " " + errors.take(4))
            fun completion(name: String, prefix: String, expected: String) {
                val file = file(name)
                lateinit var editor: Editor
                var offset = -1
                app.invokeAndWait {
                    val doc = FileDocumentManager.getInstance().getDocument(file)!!
                    editor = EditorFactory.getInstance().createEditor(doc, project, file, false)
                    val start = doc.text.indexOf(prefix)
                    check(start >= 0)
                    offset = start + prefix.length
                    editor.caretModel.moveToOffset(offset)
                }
                val variants = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
                try {
                    ProgressManager.getInstance().runProcess(Runnable {
                        smartRead(project) {
                            val kt = PsiManager.getInstance(project).findFile(file) as KtFile
                            val pos = requireNotNull(kt.copy().findElementAt(offset - 1))
                            val parameters = CompletionParameters(pos, kt, CompletionType.BASIC, offset, 1, editor,
                                java.lang.reflect.Proxy.newProxyInstance(CompletionProcessEx::class.java.classLoader,
                                    arrayOf(CompletionProcessEx::class.java)) { _, method, _ ->
                                    when (method.name) {
                                        "isAutopopupCompletion" -> false
                                        "getProject" -> project
                                        "getEditor" -> editor
                                        "getCaret" -> editor.caretModel.currentCaret
                                        "getOffsetMap" -> OffsetMap(editor.document)
                                        "hashCode" -> 1
                                        "equals" -> false
                                        else -> null
                                    }
                                } as CompletionProcess)
                            val service = CompletionService.getCompletionService()
                            service.performCompletion(parameters) {
                                val item = it.lookupElement
                                if (item.lookupString == expected)
                                    println("CANDIDATE ${item.javaClass.name} ${item.psiElement}")
                                if (item.psiElement is KtNamedDeclaration &&
                                    (expected != "body" || item.psiElement is KtNamedFunction))
                                    variants += item.lookupString
                            }
                        }
                    }, EmptyProgressIndicator())
                    println("COMPLETION $prefix -> " + variants.take(14))
                    check(expected in variants) { "Missing $expected for $prefix" }
                } finally {
                    app.invokeAndWait { EditorFactory.getInstance().releaseEditor(editor) }
                }
            }
            completion("ReadingRules", "book.na", "name")
            completion("Controls", ".colorScheme.onS", "onSurfaceVariant")
            completion("Connect", ".fontS", "fontSize")
            completion("Host", "        bod", "body")
            check(errors.isEmpty())
            fun navigation(name: String, needle: String, targetName: String, expected: String?) {
                val v = file(name)
                lateinit var editor: Editor
                app.invokeAndWait {
                    editor = EditorFactory.getInstance().createEditor(requireNotNull(manager.getDocument(v)), project, v, false)
                    editor.caretModel.moveToOffset(editor.document.text.indexOf(needle))
                }
                try {
                    smartRead(project) {
                        val psi = PsiManager.getInstance(project).findFile(v) as KtFile
                        val at = psi.text.indexOf(needle)
                        check(at >= 0) { needle }
                        val reference = psi.findReferenceAt(at)!!
                        val declaration = reference.resolve()!!
                        // The platform exposes the same public static method in both IDEs.
                        // Kotlin's generated Companion is only present on platform 263.
                        val action = com.intellij.codeInsight.navigation.actions.GotoDeclarationAction::class.java
                            .getMethod("findTargetElement", com.intellij.openapi.project.Project::class.java,
                                Editor::class.java, Integer.TYPE)
                        val nav = action.invoke(null, project, editor, at + 1) as? com.intellij.psi.PsiElement
                            ?: error("No navigation result for $needle")
                        val dest = nav.containingFile
                        println("GOTO $needle at $at -> ${declaration.containingFile.name} -> ${dest.name} ${nav.textOffset}")
                        check(dest.name == targetName)
                        if (expected != null) check(dest.text.startsWith(expected, nav.textOffset))
                    }
                } finally {
                    app.invokeAndWait { EditorFactory.getInstance().releaseEditor(editor) }
                }
            }
            navigation("Books","recentBooks(reading)","ReadingRules.kt","recentBooks")
            navigation("Connect","fontSize(23)","kflutter-ui.kt","fontSize")
            navigation("Controls","Text(\"FlLegado","text.dart","Text")
            navigation("Controls","onSurfaceVariant","color_scheme.dart","onSurfaceVariant")
            navigation("Host","body { SafeArea","scaffold.dart","body")
            val controls = file("Controls")
            val document = smartRead(project) {
                requireNotNull(manager.getDocument(controls))
            }
            val body = document.text
            fun controlsDraft(value: String) {
                app.invokeAndWait {
                    com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project, Runnable {
                        document.setText(value)
                    })
                    com.intellij.psi.PsiDocumentManager.getInstance(project).commitDocument(document)
                }
            }
            controlsDraft("// 📖 unsaved\n" + body)
            navigation("Controls","Text(\"FlLegado","text.dart","Text")
            controlsDraft(body)
            if (java.lang.Boolean.getBoolean("kdart.probe.preview")) checkPreview(project, root)
            root.resolve("verified").writeText(result)
            exitProcess(0)
        } catch (t: Throwable) {
            t.printStackTrace()
            exitProcess(1)
        }
    }
}

private fun checkShelf(project: com.intellij.openapi.project.Project, root: File) {
    val files = listOf("Shelf.kt", "main.dart", "catalog.dart").map {
        LocalFileSystem.getInstance().refreshAndFindFileByIoFile(root.resolve(it))!!
    }
    smartRead(project) {
        val psi = files.map { requireNotNull(PsiManager.getInstance(project).findFile(it)) }
        val origins = project.getService(dev.evilkt.kmr.intellij.SourceOrigins::class.java)
        val from = psi.first()
        val at = from.text.indexOf("findBook(id)")
        check(at > 0)
        val result = requireNotNull(origins.redirect(from.findElementAt(at)!!))
        check(result.containingFile.name == "catalog.dart")
        check(result.containingFile.text.startsWith("lookup", result.textOffset))
        val caller = psi[1]
        val answer = requireNotNull(origins.incoming(caller, caller.text.indexOf("summary(7)")))
        check(answer.containingFile == from && from.text.startsWith("summary", answer.textOffset))
        println("GOTO findBook -> catalog.dart:lookup, main.dart -> Shelf.kt:summary")
    }
    com.intellij.openapi.application.ApplicationManager.getApplication().invokeAndWait {
        val manager = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance()
        val documents = listOf(files.first(), files.last()).associate { it.name to requireNotNull(manager.getDocument(it)) }
        val original = documents.mapValues { it.value.text }
        val changed = original.mapValues { it.value.replace("lookup", "lookupPreview") }
        check(changed.all { it.value != original[it.key] })
        dev.evilkt.kmr.intellij.WorkspaceEdits.apply(project, documents, changed) {
            check(documents.all { it.value.text == original[it.key] })
        }
        check(documents.all { it.value.text == changed[it.key] })
        val undo = com.intellij.openapi.command.undo.UndoManager.getInstance(project)
        check(undo.isUndoAvailable(null))
        undo.undo(null)
        check(documents.all { it.value.text == original[it.key] })
        println("PASS one IntelliJ undo restores both Kotlin and Dart documents")
    }
}

private fun checkEnvironments(project: com.intellij.openapi.project.Project, box: File) {
    val workspace = dev.evilkt.kmr.intellij.KotlinWorkspace
    val source = box.resolve("shared").apply { mkdirs() }
    val sibling = box.resolve("sibling").apply { mkdirs() }
    val generated = box.resolve("managed")
    fun header(target: String) = workspace.prepare(generated, target, mapOf(
        "api.kt" to "package $target\ninterface View".toByteArray()))
    val one = header("jvm")
    val two = header("js")
    val first = workspace.attach(project, "multiple", listOf(source, sibling), one, emptyList())
    val second = workspace.attach(project, "multiple", listOf(source, sibling), two, emptyList())
    check(first == second)
    smartRead(project) {
        val roots = com.intellij.openapi.roots.ModuleRootManager.getInstance(second).sourceRoots
            .map { File(it.path).canonicalFile }
        check(roots.containsAll(listOf(source, sibling, two)) && one !in roots) { roots }
    }
    check(workspace.prepare(generated, "jvm", emptyMap()).listFiles()!!.none { it.extension == "kt" })
    println("PASS multiple source roots and retiring old target declarations")
}
