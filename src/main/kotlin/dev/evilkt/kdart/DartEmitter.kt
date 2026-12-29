package dev.evilkt.kdart

import com.google.gson.Gson
import dev.evilkt.kmr.compiler.ModuleAnalysis
import dev.evilkt.kmr.compiler.Span
import dev.evilkt.kmr.type.*
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.*

/**
 * FIR owns symbol and type decisions. PSI supplies the source expression tree that
 * KMR's portable snapshot deliberately omits. No source text is evaluated.
 */
internal class DartEmitter(analysis: ModuleAnalysis) : DartSourceModel(analysis) {
    internal val properties = DartProperties(this)
    private val files = model.files.associateBy { it.id }
    private val dartMethods = model.files.filter { it.id.startsWith("bindings/") && it.id != DSL_HEADER }
        .flatMap { it.declarations }.filterIsInstance<ClassDeclaration>().flatMap { it.declarations }
        .filterIsInstance<FunctionDeclaration>().mapNotNull { model.origins[it.id] }.toSet()
    private val symbols = mutableMapOf<Span, String>()
    private val calls = mutableMapOf<Span, DartCall>()
    private val imports = linkedSetOf<String>()
    private var callbackParameters = emptySet<String>()
    private var callbackProperties = emptyMap<Span, String>()
    private val gson = Gson()
    internal var ui: FlutterDsl? = null
        private set
    private var extensions: DartLanguage? = null
    val generatedUnits = linkedMapOf<String, String>()
    internal fun useDeclaration(node: KtDeclaration) { extensions?.use(node) }
    internal fun requireLibrary(name: String) { imports += name }

    internal fun symbol(origin: Span): String? = symbols[origin]
    internal fun environmentKey(value: KtExpression, type: String, name: String): String =
        ui?.environmentKey(value, type, name) ?: unsupported(value, "missing kFlutter DSL")

    internal fun flutter() { imports += "kflutter" }

    internal fun sdkFunction(call: KtCallExpression): KtNamedFunction? = extensions?.bound(call) as? KtNamedFunction

    internal fun withCallbacks(properties: Map<Span, String>, render: () -> String): String {
        val previous = callbackParameters
        callbackParameters = properties.values.toSet()
        callbackProperties = properties
        return try { render() } finally {
            callbackParameters = previous
            callbackProperties = emptyMap()
        }
    }

    fun generate(): String = withPsi { factory, parsed ->
        if (DSL_HEADER in files) ui = FlutterDsl(this, factory)
        val sdk = dartSdkHeaders(analysis.input)
        if (sdk.isNotEmpty()) {
            extensions = DartLanguage(this, parsed, sdk.map { factory.createFile(it.path, it.text) })
        }
        val ordinary = mutableListOf<KtDeclaration>()
        val topLevel = mutableListOf<KtProperty>()
        val declarations = analysis.input.sources.flatMap { source ->
            val file = parsed.getValue(source.path)
            if (extensions?.header(file) == true) return@flatMap emptyList()
            ui?.reads?.register(file)
            val snapshot = files.getValue(source.path)
            file.declarations.mapNotNull { node ->
                if (extensions != null && node !is KtNamedFunction && extensions!!.regular(node)) {
                    ordinary += node
                    return@mapNotNull null
                }
                if (node is KtClass && ui != null) {
                    ui!!.registerView(node, snapshot)
                    return@mapNotNull null
                }
                if (node is KtProperty) {
                    val field = properties.info(node)
                    val public = snapshot.exports.any { model.origins[it.declaration.id] == field.origin }
                    val name = identifier(node, field.name)
                    val emitted = if (public) name else "_$name"
                    if (emitted in symbols.values) unsupported(node, "conflicting Dart name $emitted")
                    symbols[field.origin] = emitted
                    topLevel += node
                    return@mapNotNull null
                }
                if (node !is KtNamedFunction) unsupported(node, "expected a top-level function or property")
                val function = snapshot.declarations.filterIsInstance<FunctionDeclaration>()
                    .singleOrNull { it.name == node.name }
                    ?: unsupported(node, "expected one FIR function per name, overloads are unsupported")
                val name = identifier(node, function.name)
                val public = snapshot.exports.any { it.declaration.id == function.id }
                val emitted = if (public) name else "_$name"
                if (emitted in symbols.values) unsupported(node, "conflicting Dart name $emitted")
                symbols[model.origins.getValue(function.id)] = emitted
                ui?.registerModifier(node, function, emitted)
                node to function
            }
        }
        val libraries = dartLibraries(analysis.input).associateBy { it["library"].asString }
        for (file in model.files.filter { it.id.startsWith("bindings/") && it.id != DSL_HEADER }) {
            val library = file.id.substringAfterLast('/').removeSuffix(".kt")
            val functions = libraries.getValue(library)["functions"].asJsonArray
                .map { it.asJsonObject }.associateBy { it["name"].asString }
            for (fn in file.declarations.filterIsInstance<FunctionDeclaration>()) {
                val target = model.origins.getValue(fn.id)
                calls[target] = DartCall("_d_$library", functions.getValue(fn.name))
            }
        }
        val units = dartUnits(analysis.input)
        val names = units.flatMap { (unit, paths) -> paths.map { it to unit } }.toMap()
        if ("main" in units) {
            val entry = declarations.singleOrNull { (node, fn) ->
                names[node.containingKtFile.name] == "main" && fn.name == "main"
            }
            require(entry != null && symbols[model.origins[entry.second.id]] == "main" &&
                entry.second.parameters.isEmpty() && entry.second.extensionReceiver == null &&
                entry.second.typeParameterCount == 0 &&
                (entry.second.result as? ClassType)?.classifier?.key == "kotlin.Unit") {
                "The main unit needs a public fun main() returning Unit"
            }
        }
        for (unit in units.keys + "kotlin") {
            val main = unit == "kotlin"
            fun include(node: KtElement) = (names[node.containingKtFile.name] ?: "kotlin") == unit
            imports.clear()
            extensions?.begin(unit)
            val bodies = ordinary.filter(::include).map { extensions!!.declaration(it) } +
                topLevel.filter(::include).map(properties::topLevel) +
                declarations.filter { include(it.first) }.map { (node, fn) -> function(node, fn) } +
                ui?.emitViews(::include).orEmpty()
            if (declarations.any { include(it.first) && ui?.isFragment(it.second) == true }) flutter()
            generatedUnits[dartUnitFile(unit)] = buildString {
                appendLine("// Generated by kDart. Edit the Kotlin sources.")
                for (library in imports.sorted()) appendLine("import '$library.dart' as _d_$library;")
                extensions?.imports?.sorted()?.forEach { appendLine(it) }
                appendLine()
                if (main) append(properties.support())
                appendLine(bodies.joinToString("\n\n"))
            }
        }
        generatedUnits.getValue("kotlin.g.dart")
    }

    internal fun type(node: KtElement, type: KType): String = when (type) {
        is NullableType -> type(node, type.element) + "?"
        is ClassType -> {
            val name = type.classifier.key
            val refType = type.propertyReferenceType()
            val extra = extensions?.classType(node, type)
            if (extra != null) extra
            else if (refType != null) properties.handle(node, refType)
            else if (name == "kotlin.collections.List" && type.arguments.size == 1)
                "List<${type(node, type.arguments.single())}>"
            else if (ui != null && name in setOf("kflutter.Listenable", "kflutter.ChangeNotifier",
                    "kflutter.ValueListenable", "kflutter.ValueNotifier")) {
                flutter()
                val args = if (type.arguments.isEmpty()) "" else "<${type(node, type.arguments.single())}>"
                "_d_kflutter.${name.substringAfterLast('.')}" + args
            } else if (name == "kflutter.EnvironmentKey" && ui != null) {
                flutter()
                "_d_kflutter.KEnvironmentKey<${type(node, type.arguments.single())}>"
            } else if (type.arguments.isNotEmpty() && name == "kotlin.Function${type.arguments.size - 1}") {
                val args = type.arguments.dropLast(1).joinToString { type(node, it) }
                "${type(node, type.arguments.last())} Function($args)"
            } else if (type.arguments.isNotEmpty()) unsupported(node, "generic type $name")
            else when (name) {
                "kotlin.String" -> "String"
                "kotlin.Boolean" -> "bool"
                "kotlin.Long" -> "int"
                "kotlin.Int" -> if (ui != null) "int" else unsupported(node, "unmapped type $name")
                "kotlin.Double" -> "double"
                "kotlin.Unit" -> "void"
                else -> {
                    if (name.startsWith("dart.")) {
                        val library = name.removePrefix("dart.").substringBefore('.')
                        imports += library
                        "_d_$library.${name.substringAfterLast('.')}"
                    } else ui?.views?.typeName(type.classifier) ?: unsupported(node, "unmapped type $name")
                }
            }
        }
        else -> unsupported(node, "unsupported Kotlin type $type")
    }

    private fun function(node: KtNamedFunction, fn: FunctionDeclaration): String {
        val fragment = ui?.isFragment(fn) == true
        val modifier = ui?.isModifier(fn) == true
        if (extensions != null && !fragment && !modifier) {
            val name = symbols.getValue(model.origins.getValue(fn.id))
            return extensions!!.function(node, name)
        }
        if ((!modifier && (fn.extensionReceiver != null && !fragment || fn.typeParameterCount != 0)) ||
            node.hasModifier(KtTokens.SUSPEND_KEYWORD)) {
            unsupported(node, "extension, generic and suspend functions require a different ABI")
        }
        val arguments = node.valueParameters.zip(fn.parameters)
        callbackParameters = arguments.filter { (_, t) ->
            t is ClassType && t.classifier.key.startsWith("kotlin.Function")
        }.mapNotNull { it.first.name }.toSet()
        val params = arguments.joinToString { (param, t) ->
            if (param.hasDefaultValue() || param.isVarArg) unsupported(param, "default and vararg parameters")
            "${type(param, t)} ${identifier(param, param.name)}"
        }
        val name = symbols.getValue(model.origins.getValue(fn.id))
        if (fragment) return ui!!.fragment(node, fn, name, params)
        if (modifier) return ui!!.modifier(node, name, params)
        val signature = "${type(node, fn.result)} $name($params)"
        val body = node.bodyExpression ?: unsupported(node, "function needs an implementation")
        return if (body is KtBlockExpression) {
            val code = body.statements.joinToString("\n") { statement(it) }
            "$signature {\n$code\n}"
        } else "$signature => ${expr(body)};"
    }

    // Preserve Kotlin's first-match order and evaluate the optional subject
    // exactly once, including non-constant labels and short-circuit alternatives.
    internal fun whenValue(node: KtWhenExpression, emit: (KtExpression) -> String) =
        "(() { ${whenCode(node, true, emit)} })()"

    private fun whenCode(node: KtWhenExpression, returns: Boolean, emit: (KtExpression) -> String = ::expr): String {
        if (node.subjectVariable != null) unsupported(node, "declare the when subject with a preceding val")
        if (returns && node.entries.none { it.isElse }) unsupported(node, "value when requires else")
        val subject = node.subjectExpression
        val local = "_subject${node.textOffset}"
        return buildString {
            if (subject != null) append("final $local = ${expr(subject)}; ")
            for ((index, entry) in node.entries.withIndex()) {
                if (entry.guard != null) unsupported(entry, "when guards")
                if (index > 0) append(" else ")
                if (!entry.isElse) {
                    val check = entry.conditions.joinToString(" || ") { condition ->
                        val value = (condition as? KtWhenConditionWithExpression)?.expression
                            ?: unsupported(condition, "expected a when value or condition")
                        if (subject == null) "(${expr(value)})" else "($local == ${expr(value)})"
                    }
                    append("if ($check) ")
                }
                val branch = entry.expression ?: unsupported(entry, "expected a when branch")
                append("{ ")
                if (returns) {
                    val lines = (branch as? KtBlockExpression)?.statements ?: listOf(branch)
                    if (lines.isEmpty() || lines.any { it is KtReturnExpression }) {
                        unsupported(entry, "an expression branch needs a final value, not a non-local return")
                    }
                    for (step in lines.dropLast(1)) append(statement(step))
                    append("return ${emit(lines.last())};")
                } else append(statement(branch))
                append(" }")
            }
        }
    }

    internal fun statement(node: KtExpression): String = extensions?.statement(node) ?: when (node) {
        is KtWhenExpression -> "{ ${whenCode(node, returns = false)} }"
        is KtBlockExpression -> node.statements.joinToString(" ") { statement(it) }
        is KtIfExpression -> {
            val otherwise = node.`else`?.let { " else { ${statement(it)} }" }.orEmpty()
            "if (${expr(node.condition!!)}) { ${statement(node.then!!)} }$otherwise"
        }
        is KtReturnExpression -> "  return" + (node.returnedExpression?.let { " " + expr(it) } ?: "") + ";"
        is KtProperty -> {
            if (node.isVar || node.hasDelegate()) unsupported(node, "only simple local val is supported")
            val value = node.initializer ?: unsupported(node, "missing initializer")
            val name = identifier(node, node.name)
            if (value is KtBinaryExpression && value.operationToken == KtTokens.ELVIS && value.right is KtReturnExpression) {
                // The receiver is evaluated once, and Dart promotion applies after the early return.
                val fallback = statement(value.right!!).trim()
                "  final $name = ${expr(value.left!!)};\n  if ($name == null) $fallback"
            } else "  final $name = ${expr(value)};"
        }
        else -> "  ${expr(node)};"
    }

    internal fun lambda(node: KtLambdaExpression, receiver: String? = null, returnsValue: Boolean = false): String {
        val params = node.valueParameters.mapIndexed { i, param ->
            if (param.name == "_") "_unused$i" else identifier(param, param.name)
        }
        val statements = node.bodyExpression?.statements.orEmpty()
        val outer = callbackParameters
        callbackParameters = outer + params
        try {
            val arguments = receiver?.let { "($it)" } ?: params.joinToString(", ", "(", ")")
            val conditional = statements.singleOrNull() as? KtIfExpression
            if (statements.size == 1 && statements.single() !is KtProperty &&
                (returnsValue || statements.single() !is KtWhenExpression) &&
                (conditional == null || conditional.`else` != null && conditional.then !is KtBlockExpression)) {
                return "$arguments => ${expr(statements.single())}"
            }
            val lines = statements.mapIndexed { index, item ->
                if (returnsValue && index == statements.lastIndex) "return ${expr(item)};"
                else statement(item)
            }
            return "$arguments { ${lines.joinToString(" ")} }"
        } finally {
            callbackParameters = outer
        }
    }

    internal fun expr(node: KtExpression): String = extensions?.expression(node) ?: when (node) {
        is KtWhenExpression -> "(() { ${whenCode(node, returns = true)} })()"
        is KtParenthesizedExpression -> "(${expr(node.expression!!)})"
        is KtCallableReferenceExpression -> properties.reference(node)
        is KtThisExpression -> "this"
        is KtNameReferenceExpression -> ui?.reads?.local(node) ?: target(node)?.let(::symbol)
            ?: identifier(node, node.getReferencedName())
        is KtConstantExpression -> when (node.node.firstChildNode.elementType) {
            KtTokens.INTEGER_LITERAL -> node.text.removeSuffix("L").replace("_", "")
            KtTokens.FLOAT_LITERAL -> node.text.replace("_", "")
            else -> if (node.text in setOf("true", "false", "null")) node.text
                    else unsupported(node, "literal ${node.text}")
        }
        is KtStringTemplateExpression -> node.entries.joinToString("", "\"", "\"") { part ->
            val expression = part.expression
            if (expression != null) "\${" + expr(expression) + "}"
            else {
                val text = (part as? KtEscapeStringTemplateEntry)?.unescapedValue ?: part.text
                gson.toJson(text).drop(1).dropLast(1).replace("$", "\\$")
            }
        }
        is KtArrayAccessExpression -> {
            if (extensions == null && library[span(node)]?.callable != "kotlin.collections.List.get") unsupported(node, "expected a List index")
            "${expr(node.arrayExpression!!)}[${expr(node.indexExpressions.single())}]"
        }
        is KtDotQualifiedExpression, is KtSafeQualifiedExpression -> {
            val access = node as KtQualifiedExpression
            val selector = access.selectorExpression ?: unsupported(node, "missing selector")
            val call = library[span(node)]?.callable
            val property = when (selector) {
                is KtNameReferenceExpression -> if (call == "kotlin.collections.List.size") "length"
                    else identifier(selector, selector.getReferencedName())
                is KtCallExpression -> {
                    val method = identifier(selector, (selector.calleeExpression as? KtNameReferenceExpression)?.getReferencedName())
                    if (selector.valueArguments.any { it.isNamed() || it.isSpread })
                        unsupported(selector, "use positional arguments on member calls")
                    val args by lazy { selector.valueArguments.joinToString { expr(it.getArgumentExpression()!!) } }
                    val ref = target(selector)
                    when {
                        ref in dartMethods || ui?.views?.isMethod(ref) == true || call in setOf(
                            "kotlin.reflect.KProperty0.get", "kotlin.reflect.KMutableProperty0.get",
                            "kotlin.reflect.KMutableProperty0.set") -> "$method($args)"
                        call in setOf("kotlin.Long.toInt", "kotlin.Int.toLong", "kotlin.Double.toInt",
                            "kotlin.Double.toLong") -> "toInt()"
                        call in setOf("kotlin.Int.toDouble", "kotlin.Long.toDouble") -> "toDouble()"
                        call in setOf("kotlin.collections.List.isEmpty", "kotlin.text.isEmpty", "kotlin.String.isEmpty",
                            "kotlin.text.isNotEmpty", "kotlin.collections.isNotEmpty") -> method
                        call == "kotlin.text.trim" && selector.valueArguments.isEmpty() -> "trim()"
                        call == "kotlin.text.lowercase" && selector.valueArguments.isEmpty() -> "toLowerCase()"
                        call == "kotlin.text.contains" && selector.valueArguments.size == 1 -> "contains($args)"
                        call == "kotlin.collections.filter" -> {
                            val predicate = selector.valueArguments.singleOrNull()?.getArgumentExpression()
                                ?: unsupported(selector, "filter needs a predicate")
                            val fn = if (predicate is KtLambdaExpression) {
                                lambda(predicate, if (predicate.valueParameters.isEmpty()) "it" else null, returnsValue = true)
                            } else expr(predicate)
                            "where($fn).toList(growable: false)"
                        }
                        call == "kotlin.collections.drop" -> "skip($args).toList(growable: false)"
                        call == "kotlin.collections.take" -> "take($args).toList(growable: false)"
                        call == "kotlin.text.isBlank" -> "trim().isEmpty"
                        call == "kotlin.text.isNotBlank" -> "trim().isNotEmpty"
                        call == "kotlin.ranges.coerceIn" && selector.valueArguments.size == 2 -> "clamp($args)"
                        else -> unsupported(node, "unsupported member call $method ($call)")
                    }
                }
                else -> unsupported(node, "unsupported selector")
            }
            expr(access.receiverExpression) + (if (node is KtSafeQualifiedExpression) "?." else ".") + property
        }
        is KtLambdaExpression -> lambda(node)
        is KtCallExpression -> {
            val callee = node.calleeExpression as? KtNameReferenceExpression ?: unsupported(node, "indirect call")
            if (node.valueArguments.any { it.isSpread }) unsupported(node, "spread arguments")
            val target = target(node)
            val special = ui?.expression(node, target)
            special ?: extensions?.call(node) ?: emitCall(node, callee, target)
        }
        is KtPostfixExpression -> {
            val op = node.operationReference.text
            if (op != "++" && op != "--") unsupported(node, "postfix operator $op")
            "${expr(node.baseExpression!!)}$op"
        }
        is KtIfExpression -> {
            val otherwise = node.`else` ?: unsupported(node, "if expression requires else")
            "(${expr(node.condition!!)} ? ${expr(node.then!!)} : ${expr(otherwise)})"
        }
        is KtBinaryExpression -> {
            val op = when (val token = node.operationReference.text) {
                "?:" -> "??"
                "/" -> if ((library[span(node)]?.result as? ClassType)?.classifier?.key in
                    setOf("kotlin.Int", "kotlin.Long")) "~/" else "/"
                "+", "-", "*", "%", ">", "<", ">=", "<=", "==", "!=", "&&", "||", "=", "+=", "-=" -> token
                else -> unsupported(node, "operator $token")
            }
            val access = library[span(node)]
            if (op == "+" && access?.callable == "kotlin.collections.plus") {
                val result = access.result as? ClassType
                if (result?.classifier?.key != "kotlin.collections.List") unsupported(node, "expected List result")
                val operand = (access.parameters.singleOrNull() as? ClassType)?.classifier?.key
                val spread = if (operand in setOf("kotlin.collections.Iterable", "kotlin.Array")) "..." else ""
                "${type(node, result)}.unmodifiable([...${expr(node.left!!)}, $spread${expr(node.right!!)}])"
            } else {
                val result = "${expr(node.left!!)} $op ${expr(node.right!!)}"
                if (op in setOf("=", "+=", "-=")) result else "($result)"
            }
        }
        is KtPrefixExpression -> {
            val op = node.operationReference.text
            if (op !in setOf("-", "!")) unsupported(node, "prefix operator $op")
            "($op${expr(node.baseExpression!!)})"
        }
        else -> unsupported(node, "unsupported expression ${node.javaClass.simpleName}")
    }

    private fun emitCall(node: KtCallExpression, callee: KtNameReferenceExpression, target: Span?): String {
        val args = node.valueArguments.map {
            it.getArgumentName()?.asName?.asString() to expr(it.getArgumentExpression()!!)
        }
        val access = library[span(node)]
        if (access != null && access.callable in setOf("kotlin.collections.emptyList", "kotlin.collections.listOf")) {
            return "${type(node, access.result)}.unmodifiable([${args.joinToString { it.second }}])"
        }
        val binding = target?.let { calls[it] }
        if (binding != null) {
            imports += target.path.substringAfterLast('/').removeSuffix(".kt")
            return binding.emit(args)
        }
        if (args.any { it.first != null }) unsupported(node, "named arguments on Kotlin calls")
        val name = when {
            ui?.views?.isMethod(target) == true -> identifier(callee, callee.getReferencedName())
            target != null -> symbols[target] ?: callbackProperties[target]
            callee.getReferencedName() in callbackParameters -> identifier(callee, callee.getReferencedName())
            else -> null
        } ?: unsupported(node, "unmapped call ${callee.text}")
        return "$name(${args.joinToString { it.second }})"
    }
}
