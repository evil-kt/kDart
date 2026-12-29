package dev.evilkt.kdart

import dev.evilkt.kmr.compiler.*
import dev.evilkt.kmr.type.*
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.*

/** The wire carries operations, resolved symbols, types and UTF-16 offsets. No executable Dart fragments. */
internal data class IrVariable(val index: Int, val nonNull: Boolean)

internal data class IrType(
    val name: String,
    val args: List<IrType> = emptyList(),
    val nullable: Boolean = false,
    val parameter: IrVariable? = null
)

internal typealias IrNode = Map<String, Any?>

internal data class IrFile(val path: String, val unit: String, val declarations: List<IrNode>)

internal class KernelEmitter(
    analysis: ModuleAnalysis,
    private val session: KernelIrSession? = null,
    private val clean: Set<String> = emptySet(),
    private val bodyOnly: Boolean = false
) : DartSourceModel(analysis) {
    private val inputs = linkedSetOf<Span>()
    private val syntheticTypes = linkedMapOf<String, IrSymbol>()
    val loweredFiles = mutableListOf<String>()

    fun syntheticType(key: String, symbol: IrSymbol) {
        syntheticTypes[key] = symbol
        types.types[key] = symbol
    }

    fun inspectBody(target: Span) {
        inputs += target
    }

    private val functions = model.functions.associateBy { it.origin }
    private val calls = model.calls.groupBy { it.use }
    private val fields = model.properties.associateBy { it.origin }
    private val handles = model.propertyReferences.associateBy { it.use }
    private val units = dartUnits(analysis.input).flatMap { (unit, files) -> files.map { it to unit } }.toMap()
    private val declared = mutableMapOf<Span, KtNamedDeclaration>()
    private val symbols = mutableMapOf<Span, String>()
    private val binaryConstructors = mutableMapOf<String, Pair<String, String>>()
    private val importedProperties = mutableMapOf<Span, Pair<String, String>>()
    private val imports = mutableMapOf<Span, Pair<String, String>>()
    val types = KernelTypes(this)
    val expressions = KernelExpressions(this)
    private val definitions = KernelClasses(this)
    var ui: KernelUi? = null
        private set

    fun generate(): IrProgram = withPsi(session?.psi) { factory, parsed ->
        val libraries = dartLibraries(analysis.input).associateBy { it["library"].asString }
        for (file in model.files.filter { it.id.startsWith("bindings/") && it.id != DSL_HEADER }) {
            val lib = file.id.substringAfterLast('/').removeSuffix(".kt")
            check(lib in libraries) { "Missing Analyzer library $lib" }
            for (cls in libraries.getValue(lib)["classes"].asJsonArray) {
                if (cls.asJsonObject.has("constructor")) {
                    val name = cls.asJsonObject["name"].asString
                    binaryConstructors["dart.$lib.$name"] = lib to name
                }
            }
            for (prop in file.declarations.filterIsInstance<PropertyDeclaration>()) {
                importedProperties[model.origins.getValue(prop.id)] = lib to prop.name
            }
            for (fn in file.declarations.filterIsInstance<FunctionDeclaration>()) {
                imports[model.origins.getValue(fn.id)] = lib to fn.name
            }
        }
        for (source in dartSdkHeaders(analysis.input)) {
            val sdk = session?.header(source.path, source.text) ?: factory.createFile(source.path, source.text)
            types.register(sdk, true)
            collect(sdk)
        }
        for (file in parsed.values) types.register(file, false)
        if (DSL_HEADER in model.files.map { it.id }) {
            val text =
                flutterHeader(analysis.input)
            collect(session?.header(DSL_HEADER, text) ?: factory.createFile(DSL_HEADER, text))
            ui = KernelUi(this)
        }
        val names = mutableSetOf<Pair<String, String>>()
        for (file in parsed.values) {
            val index = collect(file)
            ui?.reads?.register(index)
            if (types.header(file)) continue
            for (node in file.declarations) {
                if (node !is KtNamedDeclaration) fail(node, "declaration")
                val symbol = types.targetName(node)
                if (!names.add(unit(node) to symbol)) fail(node, "duplicate Dart name $symbol (overloads are unsupported)")
                symbols[span(node)] = symbol
            }
        }
        val files =
            parsed.values.map { file ->
                if (types.header(file)) return@map IrFile(file.name, unit(file), emptyList())
                session?.reusable(file.name, clean, types.types, declared, bodyOnly)?.let { return@map it }
                loweredFiles += file.name
                inputs.clear()
                syntheticTypes.clear()
                val declarations =
                    file.declarations.flatMap { node ->
                        val flutter = ui?.declarations(node)
                        flutter
                            ?: listOf(
                                when (node) {
                                    is KtNamedFunction -> function(node)
                                    is KtProperty -> property(node, static = false)
                                    is KtClass -> definitions.klass(node)
                                    is KtTypeAlias ->
                                        node(
                                            node,
                                            "alias",
                                            "name" to name(node),
                                            "type" to types.source(node.getTypeReference()!!))
                                    else -> fail(node, "declaration ${node.javaClass.simpleName}")
                                })
                    }
                IrFile(file.name, unit(file), declarations).also { session?.store(it, inputs, syntheticTypes, declared) }
            }
        KernelPlan(analysis, types.types).build(files)
    }

    private fun collect(file: KtFile): Map<Span, KtNamedDeclaration> {
        fun index(): Map<Span, KtNamedDeclaration> = buildMap {
            file.accept(object : KtTreeVisitorVoid() {
                override fun visitDeclaration(dcl: KtDeclaration) {
                    if (dcl is KtNamedDeclaration) put(span(dcl), dcl)
                    super.visitDeclaration(dcl)
                }
            })
        }
        val items = session?.declarations(file, ::index) ?: index()
        declared.putAll(items)
        return items
    }

    fun unit(node: KtElement) = units[node.containingKtFile.name] ?: "kotlin"

    fun name(node: KtNamedDeclaration): String = symbols[span(node)] ?: types.targetName(node)

    fun fail(node: KtElement, reason: String): Nothing = unsupported(node, "Kernel backend: $reason")

    fun node(element: KtElement, op: String, vararg entries: Pair<String, Any?>): IrNode =
        linkedMapOf("op" to op, "at" to element.textRange.startOffset, "end" to element.textRange.endOffset, *entries)

    fun shape(element: KtElement) = functions[span(element)]

    fun field(element: KtElement) = fields[span(element)]

    fun handle(element: KtElement) = handles[span(element)]

    fun site(element: KtElement): CallSite? {
        val key = span(if (element is KtCallExpression) element.calleeExpression ?: element else element)
        return calls[key]?.firstOrNull { it.target != null } ?: calls[key]?.firstOrNull()
    }

    fun origin(element: KtElement) = target(element) ?: site(element)?.target

    fun binding(element: KtElement) = imports[origin(element)]

    fun bindingProperty(element: KtElement) = importedProperties[origin(element)]

    fun bindingConstructor(element: KtElement, id: String?): Pair<String, String>? {
        val (lib, name) = binaryConstructors[id] ?: return null
        return if (origin(element)?.path == "bindings/$lib.kt") lib to name else null
    }

    fun declaration(element: KtElement) = declared[origin(element)]

    fun type(node: KtElement, t: KType): IrType {
        if (t is NullableType) return type(node, t.element).copy(nullable = true)
        if (t is TypeParameter) return types.variable(node, t)
        val p = t.propertyReferenceType()
        if (p != null) {
            if (p.receivers.isNotEmpty()) fail(node, "bind the receiver of a property reference")
            return IrType(if (p.writable) "KMutableProperty0" else "KProperty0", listOf(type(node, p.value)))
        }
        if (t !is ClassType) fail(node, "unsupported type $t")
        val id =
            when (t.classifier.key) {
                "kflutter.EnvironmentKey" -> "dart.kflutter.KEnvironmentKey"
                else -> t.classifier.key
            }
        return IrType(
            id,
            t.arguments.map { arg ->
                if (arg == StarProjection) IrType("kotlin.Any", nullable = true) else type(node, arg)
            })
    }

    fun inferred(node: KtElement): IrType? {
        val value = model.expressionTypes[span(node)] ?: return null
        fun resolved(t: KType): Boolean =
            when (t) {
                is NullableType -> resolved(t.element)
                is TypeParameter -> true
                is ClassType -> t.arguments.all { resolved(it) || it == StarProjection }
                else -> false
            }
        return if (resolved(value)) type(node, value) else null
    }

    fun parameters(owner: KtElement, list: List<KtParameter>, shape: FunctionShape? = null): List<IrNode> {
        if (shape != null && list.size != shape.parameters.size) fail(owner, "unexpected parameter count")
        val parent = (owner as? KtNamedFunction)?.let(types::inherited)
        return list.mapIndexed { index, p ->
            if (p.isVarArg || p.destructuringDeclaration != null) fail(p, "vararg or destructuring")
            val base = parent?.valueParameters?.getOrNull(index)
            if (base?.defaultValue != null) inspectBody(span(base))
            val named =
                p.flag("DartNamed") ||
                    base?.flag("DartNamed") == true ||
                    (owner as? KtModifierListOwner)?.flag("DartNamed") == true ||
                    parent?.flag("DartNamed") == true
            val paramType = p.typeReference?.let(types::source) ?: type(p, shape!!.parameters[index])
            node(
                p,
                "param",
                "name" to (if (p.name == "_") "_unused$index" else name(p)),
                "type" to paramType,
                "named" to named,
                "field" to p.hasValOrVar(),
                "mutable" to p.isMutable,
                "default" to (p.defaultValue ?: base?.defaultValue)?.let(expressions::value))
        }
    }

    fun function(fn: KtNamedFunction, static: Boolean = false): IrNode {
        if (fn.receiverTypeReference != null) fail(fn, "extension function")
        val shape = shape(fn) ?: fail(fn, "missing resolved signature")
        val body = fn.bodyExpression
        val result = fn.typeReference?.let(types::source) ?: type(fn, shape.result)
        val js = types.alias(fn, "DartJS")
        if (js != null && (!fn.isTopLevel || !fn.hasModifier(KtTokens.EXTERNAL_KEYWORD)))
            fail(fn, "DartJS requires an external function")
        if (body == null && fn.hasModifier(KtTokens.EXTERNAL_KEYWORD) && js == null) fail(fn, "unbound external")
        return node(
            fn,
            "function",
            "name" to name(fn),
            "offset" to fn.textOffset,
            "js" to js,
            "typeParameters" to types.variables(fn),
            "params" to parameters(fn, fn.valueParameters, shape),
            "type" to result,
            "async" to shape.suspending,
            "static" to static,
            "factory" to fn.flag("DartFactory"),
            "body" to body?.let { expressions.body(it, !fn.hasBlockBody() && result.name != "kotlin.Unit") })
    }

    fun property(prop: KtProperty, static: Boolean = false): IrNode {
        val info = field(prop) ?: fail(prop, "missing property type")
        if (prop.setter?.hasBody() == true) fail(prop, "custom setter")
        val lazy =
            if (prop.hasDelegate()) {
                val call = prop.delegateExpression as? KtCallExpression ?: fail(prop, "delegate")
                if (call.calleeExpression?.text != "lazy") fail(prop, "delegate")
                call.lambdaArguments.single().getLambdaExpression()!!
            } else null
        val readonly = !prop.isVar || prop.setter?.hasModifier(KtTokens.PRIVATE_KEYWORD) == true
        return node(
            prop,
            "property",
            "name" to name(prop),
            "offset" to prop.textOffset,
            "type" to (prop.typeReference?.let(types::source) ?: type(prop, info.type)),
            "mutable" to prop.isVar,
            "readonly" to readonly,
            "static" to static,
            "const" to prop.hasModifier(KtTokens.CONST_KEYWORD),
            "abstract" to
                (prop.hasModifier(KtTokens.ABSTRACT_KEYWORD) || (prop.parent.parent as? KtClass)?.isInterface() == true),
            "value" to prop.initializer?.let(expressions::value),
            "lazy" to lazy?.let(expressions::value),
            "getter" to prop.getter?.let { expressions.body(it.bodyExpression!!, !it.hasBlockBody()) })
    }
}
