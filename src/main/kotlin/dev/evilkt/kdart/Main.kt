package dev.evilkt.kdart

import dev.evilkt.kmr.jvm.KotlinSourceSession
import com.google.gson.GsonBuilder
import dev.evilkt.kmr.compiler.*
import dev.evilkt.kmr.jvm.K2Frontend
import dev.evilkt.kmr.jvm.K2Incremental
import dev.evilkt.kmr.jvm.K2LiveSession
import dev.evilkt.kmr.jvm.installedPlatforms
import dev.evilkt.kmr.jvm.loadModule
import dev.evilkt.kmr.jvm.report
import dev.evilkt.kmr.type.ClassDeclaration
import dev.evilkt.kdart.kernel.KernelCompiler
import dev.evilkt.kdart.kernel.KernelSession
import dev.evilkt.kdart.kernel.inspectCommand
import dev.evilkt.kdart.kernel.prepareKernel
import dev.evilkt.kdart.kernel.projectDependencies
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ForkJoinPool
import kotlin.system.exitProcess

/** Inputs and generated files are confined to the driver's disposable build directory. */
fun main(args: Array<String>) {
    if (args.contentEquals(arrayOf("--worker"))) {
        // One foreground client's pipes. No listening socket, PID file or shared mutable compiler session.
        val json = GsonBuilder().create()
        val input = System.`in`.bufferedReader()
        CompilerSession().use { session ->
            for (line in input.lineSequence()) {
                val request = json.fromJson(line, Array<String>::class.java)
                require(request.firstOrNull() !in setOf("--dill-test", "--dill-aot", "--dill-read", "--dill-describe"))
                val code = execute(request, session)
                println("KDART_RESULT $code")
                System.out.flush()
            }
        }
    } else {
        val code = execute(args)
        if (code != 0) exitProcess(code)
    }
}

private class InvalidSource : RuntimeException()

/** Single foreground client. The driver grants --resume only for the last verified, published transaction. */
private class CompilerSession : AutoCloseable {
    val frontend = K2LiveSession(ForkJoinPool.commonPool())
    val kernel = KernelSession()
    var compiler: KernelCompiler? = null
    private val pending = mutableListOf<CompletableFuture<Void>>()

    fun schedule(action: () -> Unit) {
        pending += CompletableFuture.runAsync(action)
    }

    fun flush() {
        try {
            CompletableFuture.allOf(*pending.toTypedArray()).join()
        } finally {
            pending.clear()
            frontend.flush()
        }
    }

    private var lowering: KernelIrSession? = null
    fun lowering(): KernelIrSession = lowering ?: KernelIrSession().also { lowering = it }

    fun reset() {
        frontend.close()
        lowering?.close()
        lowering = null
        kernel.reset()
        compiler = null
    }

    private var importPsi: KotlinSourceSession? = null
    val imports: KotlinSourceSession get() = importPsi ?: KotlinSourceSession().also { importPsi = it }
    override fun close() {
        importPsi?.close()
        reset()
    }
}

private fun execute(args: Array<String>, session: CompilerSession? = null): Int {
    return try {
        try {
            compile(args, session)
        } finally {
            // Do not acknowledge a transaction until every staged output exists.
            session?.flush()
        }
        0
    } catch (_: InvalidSource) {
        1
    } catch (e: Exception) {
        if (System.getenv("KDART_DEBUG") == "1") e.printStackTrace()
        System.err.println("kDart: ${e.message}")
        2
    }
}

private fun compile(args: Array<String>, session: CompilerSession?) {
    if (args.firstOrNull() == "--imports") {
        val folder = File(args[1])
        val sources = args.drop(2).map { Source(it, folder.resolve(it).readText()) }
        fun discover(psi: KotlinSourceSession): com.google.gson.JsonObject {
            val uses = dev.evilkt.kmr.jvm.collectForeignUses(
                psi.files(sources).values, setOf("dart", "local", "pub"))
            val gson = GsonBuilder().create()
            val request = gson.toJsonTree(uses).asJsonObject
            if (folder.resolve("kflutter.dart").isFile) {
                val resource = requireNotNull(DartPlatform::class.java.getResourceAsStream("/kflutter/Ui.kt"))
                val text = resource.bufferedReader().use { it.readText() }
                val dsl = psi.factory.createFile("Ui.kt", text)
                request.add("dslTypes", gson.toJsonTree(dev.evilkt.kmr.jvm.referencedTypes(dsl)))
            }
            return request
        }
        val request = session?.let { discover(it.imports) } ?: KotlinSourceSession().use(::discover)
        folder.resolve("imports-request.json").writeText(request.toString())
        return
    }
    if (args.size >= 2 && args[0].startsWith("--dill-")) {
        if (args[0] in setOf("--dill-test", "--dill-aot", "--dill-read", "--dill-describe")) {
            inspectCommand(args)
            return
        }
        if (args[0] == "--dill-bind") {
            projectDependencies(File(args[1]))
            return
        }
        val directory = File(args[1])
        if (args[0] == "--dill-restore") {
            requireNotNull(session)
            if (args.getOrNull(2) != "--resume") session.reset()
            val plan = prepareKernel(directory, session.kernel.previousIr, session.kernel)
            session.compiler = KernelCompiler(directory, plan, session.kernel)
            return
        }
        val compiler = session?.compiler?.takeIf { it.program.dir == directory }
            ?: KernelCompiler(directory, session = session?.kernel)
        when (args[0]) {
            "--dill-emit" -> compiler.emit(
                File(args[2]), File(args[3]), args.getOrNull(4) == "--incremental",
                args.getOrNull(5)?.let(::File), args.getOrNull(6)?.let(::File))
            "--dill-delta" -> compiler.emit(File(args[2]), File(args[3]), incremental = true, delta = true)
            "--dill-imports" -> compiler.signatures(File(args[2]))
            "--dill-merge" -> compiler.merge(File(args[2]))
            "--dill-inspect" -> compiler.inspect()
            "--dill-publish" -> compiler.publish(File(args[2]), File(args[3]), args.getOrNull(4)?.let(::File))
            else -> error("Unknown Kernel action ${args[0]}")
        }
        return
    }
    val resume = session != null && args.size == 3 && args[1] == "--incremental" && args[2] == "--resume"
    require(resume || args.size == 1 || args.size == 2 && args[1] in setOf("--kernel", "--incremental")) {
        "Expected project directory [--kernel|--incremental]"
    }
    session?.compiler = null
    if (!resume) session?.reset()
    generate(File(args[0]), args.size >= 2, args.getOrNull(1) == "--incremental", session)
}

private fun generate(directory: File, kernel: Boolean, incremental: Boolean, session: CompilerSession?) {
    val input = loadModule(directory.resolve("kmr.json"))
    require(input.target == "kdart") { "The Dart emitter requires the kdart Platform" }
    val platforms = installedPlatforms()
    val cache =
        if (incremental)
            K2Incremental(
                directory.resolve("previous/frontend.json"), directory.resolve("frontend.json"),
                "kdart-1", session?.frontend, DartProjections,
                dev.evilkt.kmr.compiler.PayloadRegistry(DartProjections.codec))
        else null
    val frontend =
        Frontend(platforms) { module, headers ->
            for (header in headers) {
                val target = directory.resolve(header.path)
                target.parentFile.mkdirs()
                target.writeText(header.text)
            }
            K2Frontend(cache).analyze(module, headers)
        }
    val analysis = frontend.analyze(input)
    val gson = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()
    fun report() = directory.resolve("fir.json").writeText(gson.toJson(analysis.report()) + "\n")
    if (session != null) session.schedule(::report) else report()
    if (!analysis.result.successful) {
        for (diagnostic in analysis.result.diagnostics.filter { it.error }) {
            val span = diagnostic.span
            val text = input.sources.find { it.path == span?.path }?.text
            val at = if (span != null && text != null) location(span.path, text, span.start) else span?.path ?: "K2"
            System.err.println("$at ${diagnostic.message}")
        }
        throw InvalidSource()
    }
    // A member's owner is part of its identity. Retain the exact K2 span to
    // join usages with Analyzer's original method/getter in a Dart part.
    val members =
        analysis.result.files
            .filter { (it.id.startsWith("bindings/") || it.id.startsWith("sdk/")) && it.id != DSL_HEADER }
            .flatMap { it.declarations }
            .filterIsInstance<ClassDeclaration>()
            .flatMap { owner ->
                owner.declarations.mapNotNull { member ->
                    val origin = analysis.result.origins[member.id] ?: return@mapNotNull null
                    BindingMember(owner.name, member.name, origin)
                }
            }
    directory.resolve("bindings").mkdirs()
    directory.resolve("bindings/members.json").writeText(gson.toJson(members) + "\n")
    if (kernel) {
        val clean = cache?.takeIf { it.reason in setOf("function-bodies", "top-level-signature") }?.reused.orEmpty()
        val lowering = session?.lowering()
        val emitter = KernelEmitter(analysis, lowering, clean, cache?.reason == "function-bodies")
        val program = emitter.generate()
        if (cache != null) {
            val reused = input.sources.map { it.path }.filter { it in cache.reused }
            val stats =
                mapOf(
                    "reason" to cache.reason,
                    "loweredFiles" to emitter.loweredFiles,
                    "parsed" to cache.parsed,
                    "reusedFir" to cache.reusedFir,
                    "reused" to reused,
                    "checked" to input.sources.map { it.path }.filterNot { it in cache.reused })
            directory.resolve("frontend-stats.json").writeText(gson.toJson(stats) + "\n")
        }
        val data = lowering?.write(program, directory, session::schedule)
        if (data == null) directory.resolve("kernel.json").writeText(com.google.gson.Gson().toJson(program) + "\n")
        if (directory.resolve("target.json").isFile()) {
            val plan = prepareKernel(directory, data, session?.kernel)
            if (session != null) session.compiler = KernelCompiler(directory, plan, session.kernel)
        }
        return
    }
    val emitter = DartEmitter(analysis)
    emitter.generate()
    for ((file, output) in emitter.generatedUnits) directory.resolve(file).writeText(output)
}

private data class BindingMember(val owner: String, val name: String, val origin: Span)

internal fun location(path: String, text: String, offset: Int): String {
    val before = text.take(offset)
    return "$path:${before.count { it == '\n' } + 1}:${offset - before.lastIndexOf('\n')}"
}
