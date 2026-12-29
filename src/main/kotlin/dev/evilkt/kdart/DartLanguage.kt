package dev.evilkt.kdart

import dev.evilkt.kmr.jvm.importedClassifier

import dev.evilkt.kmr.compiler.*
import dev.evilkt.kmr.type.*
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.*
import org.jetbrains.kotlin.psi.psiUtil.containingClassOrObject
import org.jetbrains.kotlin.psi.psiUtil.getParentOfType

// Annotated external declarations describe names and signatures only. In particular,
// neither the annotation nor a manifest may provide an arbitrary Dart expression.
internal class DartLanguage(val out: DartEmitter, parsed: Map<String, KtFile>, sdk: List<KtFile>) {
    private data class Api(val uri: String, val web: String?, val prefix: String)

    private val apis = mutableMapOf<String, Api>()
    private val types = mutableMapOf<String, KtClass>()
    private val aliases = mutableMapOf<String, KtTypeAlias>()
    private val shapes = out.model.functions.associateBy { it.origin }
    private val calls = out.model.calls.groupBy { it.use }
    private val properties = out.model.properties.associateBy { it.origin }
    private val declarations = mutableMapOf<Span, KtDeclaration>()
    private val sourceUnits = dartUnits(out.analysis.input).flatMap { (unit, files) -> files.map { it to unit } }.toMap()
    private val userSources = parsed.keys
    private var currentUnit = "kotlin"
    private val headerNames = mutableMapOf<String, KtClass>()
    private val bodies = DartBodies(this)
    val imports = linkedSetOf<String>()
    private var constant = false
    internal val inConstant
        get() = constant

    init {
        val libraries = linkedMapOf<Pair<String, String?>, Api>()
        for (file in sdk + parsed.values) {
            val api = file.annotationEntries.singleOrNull { it.shortName?.asString() == "DartApi" }
            if (api != null) {
                if (file.name in userSources) {
                    file.declarations.forEach { decl ->
                        if (decl !is KtNamedFunction || !decl.hasModifier(KtTokens.EXTERNAL_KEYWORD))
                            out.unsupported(decl, "DartApi source files may contain only external functions")
                        targetName(decl)
                    }
                }
                val uris =
                    api.valueArguments.map { value ->
                        val path = stringArg(value.getArgumentExpression()!!)
                        if (!path.matches(
                            Regex("""(dart:[a-z0-9_]+|(?:package:)?(?:[A-Za-z0-9_]+/)*[A-Za-z0-9_]+(?:\.g)?\.dart)"""))) {
                            out.unsupported(value.getArgumentExpression()!!, "Invalid Dart import URI '$path'")
                        }
                        path
                    }
                val key = uris.first() to uris.getOrNull(1)
                apis[file.name] =
                    libraries.getOrPut(key) {
                        val prefix =
                            when (key.first) {
                                "dart:core" -> ""
                                "kflutter.dart" -> "_d_kflutter"
                                else -> "_sdk${libraries.size}"
                            }
                        Api(key.first, key.second, prefix)
                    }
            }
            file.accept(
                object : KtTreeVisitorVoid() {
                    override fun visitDeclaration(dcl: KtDeclaration) {
                        declarations[out.span(dcl)] = dcl
                        if (dcl is KtClass && dcl !is KtEnumEntry) {
                            val qualified = dcl.fqName?.asString() ?: return super.visitDeclaration(dcl)
                            types[qualified] = dcl
                            if (header(file)) headerNames[dcl.name!!] = dcl
                        }
                        if (dcl is KtTypeAlias) aliases[dcl.fqName!!.asString()] = dcl
                        super.visitDeclaration(dcl)
                    }
                })
        }
    }

    private fun stringArg(node: KtExpression): String {
        val literal =
            node as? KtStringTemplateExpression ?: out.unsupported(node, "a literal name is required for a Dart binding")
        return literal.entries.joinToString("") {
            if (it !is KtLiteralStringTemplateEntry) out.unsupported(node, "expected a literal Dart name")
            it.text
        }
    }

    internal fun KtModifierListOwner.has(name: String) = annotationEntries.any { it.shortName?.asString() == name }

    internal fun targetName(node: KtNamedDeclaration): String {
        val alias = node.annotationEntries.singleOrNull { it.shortName?.asString() == "DartName" }
        if (alias == null) {
            val name = out.identifier(node, node.name)
            if (name.startsWith('_') ||
                node is KtClass ||
                header(node.containingKtFile) ||
                !node.hasModifier(KtTokens.PRIVATE_KEYWORD))
                return name
            val owner = node.containingClassOrObject as? KtClass
            return if (owner != null && !regular(owner)) name else "_$name"
        }
        val binding = stringArg(alias.valueArguments.single().getArgumentExpression()!!)
        if (!binding.matches(Regex("""[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)*"""))) {
            out.unsupported(node, "DartName only accepts a name or qualified member")
        }
        return binding
    }

    fun header(file: KtFile) = file.name in apis || file.name == "sdk/Interop.kt"

    fun begin(unit: String) {
        imports.clear()
        currentUnit = unit
    }

    /** Resolve edges on demand. A VM-only library must never import an unused web or Flutter library. */
    internal fun use(target: KtDeclaration) {
        val path = target.containingKtFile.name
        if (path !in userSources || path in apis) return
        val other = sourceUnits[path] ?: "kotlin"
        if (currentUnit != other) imports += "import '${dartUnitFile(other)}';"
    }

    private fun prefix(node: KtElement): String {
        val api = apis[node.containingKtFile.name] ?: return ""
        if (api.prefix.isEmpty()) return ""
        if (api.prefix == "_d_kflutter") out.flutter()
        else {
            val alternate = api.web?.let { " if (dart.library.js_interop) '$it'" }.orEmpty()
            imports += "import '${api.uri}'$alternate as ${api.prefix};"
        }
        return api.prefix + "."
    }

    internal fun asyncImport(): String {
        imports += "import 'dart:async' as _async;"
        return "_async."
    }

    fun regular(node: KtDeclaration): Boolean {
        if (node !is KtClass) return true
        val decl =
            out.model.files
                .single { it.id == node.containingKtFile.name }
                .declarations
                .filterIsInstance<ClassDeclaration>()
                .singleOrNull { it.name == node.name }
        val kind = (decl?.supertypes?.singleOrNull() as? ClassType)?.classifier?.key
        return kind !in setOf("kflutter.View", "kflutter.Observable")
    }

    fun shape(node: KtElement): FunctionShape? = shapes[out.span(node)]

    fun site(node: KtElement): CallSite? {
        val key = out.span(if (node is KtCallExpression) node.calleeExpression ?: node else node)
        return calls[key]?.firstOrNull { it.target != null } ?: calls[key]?.firstOrNull()
    }

    fun bound(node: KtElement): KtDeclaration? = declarations[out.target(node) ?: site(node)?.target]

    private fun className(node: KtClass): String {
        use(node)
        val internal = node.hasModifier(KtTokens.PRIVATE_KEYWORD) && !header(node.containingKtFile)
        val name = targetName(node)
        return prefix(node) + (if (internal && !name.startsWith('_')) "_$name" else name)
    }

    fun classType(node: KtElement, type: ClassType): String? {
        val name = type.classifier.key
        val kind =
            when (name) {
                "kotlin.Any" -> "Object"
                "kotlin.Nothing" -> "Never"
                "kotlin.Int",
                "kotlin.Long",
                "kotlin.Short",
                "kotlin.Byte" -> "int"
                "kotlin.Char" -> "String"
                "kotlin.collections.List",
                "kotlin.collections.MutableList" -> "List"
                "kotlin.collections.Map",
                "kotlin.collections.MutableMap" -> "Map"
                "kotlin.collections.Set",
                "kotlin.collections.MutableSet" -> "Set"
                "kotlin.collections.Iterable" -> "Iterable"
                "kotlin.collections.Map.Entry",
                "kotlin.collections.MutableMap.MutableEntry" -> "MapEntry"
                "kotlin.Throwable",
                "kotlin.Exception",
                "java.lang.Exception" -> "Exception"
                "kdart.Future" -> "Future"
                else -> {
                    val declared = types[name]
                    if (declared != null) {
                        if (!header(declared.containingKtFile) && !regular(declared)) return null
                        className(declared)
                    } else aliases[name]?.also(::use)?.name ?: return null
                }
            }
        return kind +
            type.arguments.takeIf { it.isNotEmpty() }?.joinToString(", ", "<", ">") { out.type(node, it) }.orEmpty()
    }

    // Explicit types are needed for casts, signatures of external classes,
    // Kotlin generic declarations and constructor parameters.
    internal fun sourceType(ref: KtTypeReference): String {
        val node = ref.typeElement ?: out.unsupported(ref, "unresolved type")
        fun render(t: KtTypeElement): String =
            when (t) {
                is KtNullableType -> render(t.innerType!!) + "?"
                is KtFunctionType -> {
                    val parameters = t.parameters.joinToString { sourceType(it.typeReference!!) }
                    "${sourceType(t.returnTypeReference!!)} Function($parameters)"
                }
                is KtUserType -> {
                    val name = t.referencedName!!
                    val args =
                        t.typeArguments
                            .takeIf { it.isNotEmpty() }
                            ?.joinToString(", ", "<", ">") { it.typeReference?.let(::sourceType) ?: "Object?" }
                            .orEmpty()
                    val base =
                        when (name) {
                            "String",
                            "Future",
                            "Map",
                            "Iterable",
                            "List",
                            "Set",
                            "Exception" -> name
                            "Boolean" -> "bool"
                            "Int",
                            "Long",
                            "Byte",
                            "Short" -> "int"
                            "Double",
                            "Float" -> "double"
                            "Unit" -> "void"
                            "Nothing" -> "Never"
                            "Any",
                            "Throwable" -> "Object"
                            "MutableList" -> "List"
                            "MutableMap" -> "Map"
                            "MutableSet" -> "Set"
                            else -> {
                                val own = types[ref.containingKtFile.packageFqName.asString() + "." + name]
                                val klass = ref.containingKtFile.importedClassifier(name, types) ?: own ?: headerNames[name]
                                val alias = aliases[ref.containingKtFile.packageFqName.asString() + "." + name]
                                if (alias != null) use(alias)
                                if (klass != null) className(klass)
                                else if (out.model.files.any { f ->
                                    f.id == "bindings/kflutter.kt" &&
                                        f.declarations.any { it is ClassDeclaration && it.name == name }
                                }) {
                                    out.flutter()
                                    "_d_kflutter.$name"
                                } else out.identifier(ref, name)
                            }
                        }
                    base + args
                }
                else -> out.unsupported(ref, "unsupported type reference")
            }
        return render(node)
    }

    private fun named(owner: KtModifierListOwner, p: KtParameter): Boolean = owner.has("DartNamed") || p.has("DartNamed")

    private fun defaultValue(param: KtParameter): String {
        val value = param.defaultValue ?: return ""
        val previous = constant
        constant = true
        return try {
            " = " + out.expr(value)
        } finally {
            constant = previous
        }
    }

    // K2 resolves default arguments on the declared base method. Dart needs
    // the same optional contract written on each concrete override.
    private fun inheritedParameters(owner: KtModifierListOwner): List<KtParameter> {
        if (owner !is KtNamedFunction || !owner.hasModifier(KtTokens.OVERRIDE_KEYWORD)) return emptyList()
        val cls = owner.containingClassOrObject ?: return emptyList()
        val model =
            out.model.files
                .firstOrNull { it.id == cls.containingKtFile.name }
                ?.declarations
                ?.filterIsInstance<ClassDeclaration>()
                ?.firstOrNull { it.name == cls.name } ?: return emptyList()
        for (parent in model.supertypes.filterIsInstance<ClassType>()) {
            val base = types[parent.classifier.key] ?: continue
            if (header(base.containingKtFile)) continue
            val fn =
                base.declarations.filterIsInstance<KtNamedFunction>().singleOrNull {
                    it.name == owner.name && it.valueParameters.size == owner.valueParameters.size
                } ?: continue
            return fn.valueParameters
        }
        return emptyList()
    }

    private fun parameters(owner: KtModifierListOwner, params: List<KtParameter>, fields: Boolean = false): String {
        var suffix = ""
        val base = inheritedParameters(owner)
        val parts =
            params.mapIndexed { index, p ->
                val default = if (p.hasDefaultValue()) p else base.getOrNull(index) ?: p
                if (p.isVarArg) out.unsupported(p, "vararg in a Dart API")
                val isNamed = named(owner, p) || default.has("DartNamed")
                val start =
                    when {
                        isNamed -> "{"
                        default.hasDefaultValue() -> "["
                        else -> ""
                    }
                if (suffix.isNotEmpty() && start != suffix)
                    out.unsupported(
                        p, "Dart requires required positional arguments first, followed by named OR optional arguments")
                val opening = if (suffix.isEmpty()) start else ""
                suffix = start
                val required = if (isNamed && !default.hasDefaultValue()) "required " else ""
                val type = if (fields && p.hasValOrVar()) "this." else sourceType(p.typeReference!!) + " "
                opening + required + type + targetName(p) + defaultValue(default)
            }
        return parts.joinToString(", ") +
            when (suffix) {
                "{" -> "}"
                "[" -> "]"
                else -> ""
            }
    }

    fun function(node: KtNamedFunction, name: String = targetName(node), companion: KtClass? = null): String {
        if (node.receiverTypeReference != null) out.unsupported(node, "ordinary extension function")
        val shape = shape(node)
        val suspend = node.hasModifier(KtTokens.SUSPEND_KEYWORD)
        val type =
            node.typeReference?.let(::sourceType)
                ?: shape?.let { out.type(node, it.result) }
                ?: out.unsupported(node, "a public function needs a resolved signature")
        val sig = if (suspend) "Future<$type>" else type
        val factory = node.has("DartFactory")
        val leading =
            when {
                factory -> "factory ${className(companion ?: out.unsupported(node,"place a Dart factory in a companion"))}."
                companion != null -> "static $sig "
                node.hasModifier(KtTokens.OVERRIDE_KEYWORD) -> "@override $sig "
                else -> "$sig "
            }
        val generics = node.typeParameters.takeIf { it.isNotEmpty() }?.joinToString(", ", "<", ">") { it.name!! }.orEmpty()
        val signature = "$leading$name$generics(${parameters(node, node.valueParameters)})"
        val js = node.annotationEntries.singleOrNull { it.shortName?.asString() == "DartJS" }
        if (js != null) {
            if (!node.isTopLevel || !node.hasModifier(KtTokens.EXTERNAL_KEYWORD) || suspend)
                out.unsupported(node, "DartJS requires an external top-level function")
            val member = stringArg(js.valueArguments.single().getArgumentExpression()!!)
            if (!member.matches(Regex("""[A-Za-z_][A-Za-z0-9_]*(\.[A-Za-z_][A-Za-z0-9_]*)*""")))
                out.unsupported(node, "DartJS only accepts a JavaScript member name")
            val interop = headerNames.getValue("JSAny")
            return "@${prefix(interop)}JS('$member') external $signature;"
        }
        if (node.hasModifier(KtTokens.EXTERNAL_KEYWORD))
            out.unsupported(node, "external functions require DartApi or DartJS")
        val expr = node.bodyExpression ?: return "$signature;"
        val body = if (expr is KtBlockExpression) "{ ${out.statement(expr)} }" else "=> ${out.expr(expr)};"
        return signature + (if (suspend) " async " else " ") + body
    }

    private fun privateSetter(node: KtProperty) = node.setter?.hasModifier(KtTokens.PRIVATE_KEYWORD) == true

    private fun storage(node: KtProperty) = if (privateSetter(node)) "_${targetName(node)}" else targetName(node)

    private fun property(node: KtProperty, inClass: Boolean, static: Boolean = false): String {
        val desc = properties[out.span(node)] ?: out.unsupported(node, "missing property type")
        val type = node.typeReference?.let(::sourceType) ?: out.type(node, desc.type)
        val name = targetName(node)
        val start = (if (node.hasModifier(KtTokens.OVERRIDE_KEYWORD)) "@override " else "") + if (static) "static " else ""
        if (node.setter?.hasBody() == true) out.unsupported(node, "custom setters")
        val getter = node.getter?.bodyExpression
        if (getter != null) {
            if (node.isVar) out.unsupported(node, "custom setters")
            return "$start$type get $name " +
                if (getter is KtBlockExpression) "{ ${out.statement(getter)} }" else "=> ${out.expr(getter)};"
        }
        if (node.hasDelegate()) {
            val lazy = node.delegateExpression as? KtCallExpression ?: out.unsupported(node, "unsupported delegate")
            if (lazy.calleeExpression?.text != "lazy" || node.isVar) out.unsupported(lazy, "use lazy { ... }")
            val body = lazy.lambdaArguments.single().getLambdaExpression()!!
            return "$start late final $type $name = (${bodies.lambda(body,true)})();"
        }
        if (node.hasModifier(KtTokens.ABSTRACT_KEYWORD) ||
            (node.containingClassOrObject as? KtClass)?.isInterface() == true)
            return "$start$type get $name;"
        val isConst = node.hasModifier(KtTokens.CONST_KEYWORD)
        val mutable = node.isVar
        val init = node.initializer
        val keyword = if (isConst) "const " else if (mutable) "" else "final "
        // Kotlin instance initializers are eager and execute in declaration order.
        if (privateSetter(node)) {
            val field = storage(node)
            val value =
                if (inClass && !static) "late $type $field;"
                else {
                    val expr = init ?: out.unsupported(node, "top-level private setter needs an initializer")
                    (if (static) "static " else "") + "$type $field = ${out.expr(expr)};"
                }
            return "$value\n$start$type get $name => $field;"
        }
        if (inClass && !static) return "${start}late $keyword$type $name;"
        val initializer = init?.let { " = ${out.expr(it)}" }.orEmpty()
        return "$start$keyword$type $name$initializer;"
    }

    fun declaration(node: KtDeclaration): String =
        when (node) {
            is KtProperty -> property(node, false)
            is KtTypeAlias -> "typedef ${node.name} = ${sourceType(node.getTypeReference()!!)};"
            is KtClass -> klass(node)
            else -> out.unsupported(node, "unsupported declaration")
        }

    private fun klass(node: KtClass): String = buildString {
        val name = className(node)
        if (node.isEnum()) {
            val values = node.declarations.map { (it as? KtEnumEntry)?.name ?: out.unsupported(it, "enum member") }
            append("enum $name { ${values.joinToString()} }")
            return@buildString
        }
        if (node.isData() || node.typeParameters.isNotEmpty())
            out.unsupported(node, "data or generic classes need a separate ABI")
        val kind =
            when {
                node.isInterface() -> "abstract interface class"
                node.hasModifier(KtTokens.ABSTRACT_KEYWORD) -> "abstract class"
                else -> "class"
            }
        val parents = node.superTypeListEntries
        val parent = parents.filterIsInstance<KtSuperTypeCallEntry>().singleOrNull()
        val base = parent?.typeReference?.let(::sourceType)
        val extends = if (base == null || base == "Exception") "" else " extends $base"
        val contracts = parents.filterNot { it is KtSuperTypeCallEntry }.map { it.typeReference!! }
        val (mixins, interfaces) =
            contracts.partition {
                val n = (it.typeElement as? KtUserType)?.referencedName
                headerNames[n]?.has("DartMixin") == true
            }
        val with = if (mixins.isEmpty()) "" else mixins.joinToString(", ", " with ") { sourceType(it) }
        val impl = interfaces.map(::sourceType) + listOfNotNull(base?.takeIf { it == "Exception" })
        appendLine(
            "$kind $name$extends$with" + (if (impl.isEmpty()) "" else impl.joinToString(", ", " implements ")) + " {")
        val init = mutableListOf<String>()
        for (param in node.primaryConstructorParameters) {
            if (!param.hasValOrVar()) continue
            val final = if (param.isMutable) "" else "final "
            val override = if (param.hasModifier(KtTokens.OVERRIDE_KEYWORD) && base != "Exception") "@override " else ""
            appendLine("$override$final${sourceType(param.typeReference!!)} ${targetName(param)};")
        }
        for (member in node.declarations) {
            when (member) {
                is KtProperty -> {
                    appendLine(property(member, true))
                    if (!member.hasDelegate())
                        member.initializer?.let { init += "this.${storage(member)} = ${out.expr(it)};" }
                }
                is KtNamedFunction -> appendLine(function(member))
                is KtClassInitializer -> init += out.statement(member.body!!)
                is KtObjectDeclaration -> {
                    if (!member.isCompanion()) out.unsupported(member, "expected a companion object")
                    for (item in member.declarations) when (item) {
                        is KtProperty -> appendLine(property(item, true, true))
                        is KtNamedFunction -> appendLine(function(item, companion = node))
                        else -> out.unsupported(item, "unsupported companion declaration")
                    }
                }
                else -> out.unsupported(member, "unsupported class declaration")
            }
        }
        if (!node.isInterface()) {
            val const = if (node.has("DartConst")) "const " else ""
            val args = parameters(node, node.primaryConstructorParameters, true)
            val private = if (node.primaryConstructor?.hasModifier(KtTokens.PRIVATE_KEYWORD) == true) "._" else ""
            val superArgs = parent?.valueArguments.orEmpty()
            val superClass =
                parent?.typeReference?.typeElement?.let { (it as? KtUserType)?.referencedName }?.let { headerNames[it] }
            val superCall =
                if (base == "Exception" || superArgs.isEmpty()) ""
                else
                    " : super(" +
                        superArgs
                            .mapIndexed { index, arg ->
                                val key = arg.getArgumentName()?.asName?.asString()
                                val param =
                                    if (key == null) superClass?.primaryConstructorParameters?.getOrNull(index)
                                    else superClass?.primaryConstructorParameters?.find { it.name == key }
                                val label =
                                    if (param != null && superClass != null && named(superClass, param))
                                        targetName(param) + ": "
                                    else ""
                                label + out.expr(arg.getArgumentExpression()!!)
                            }
                            .joinToString() +
                        ")"
            if (const.isNotEmpty() && init.isNotEmpty()) out.unsupported(node, "a const constructor cannot have statements")
            appendLine(
                "$const$name$private($args)$superCall" + if (init.isEmpty()) ";" else " { ${init.joinToString(" ")} }")
        }
        append("}")
    }

    fun reference(node: KtNameReferenceExpression): String? {
        val target = bound(node)
        if (target != null) use(target)
        if (target is KtProperty && header(target.containingKtFile) && target.isTopLevel) {
            return prefix(target) + targetName(target)
        }
        if (target is KtProperty && !header(target.containingKtFile)) {
            if (privateSetter(target) && target.containingClassOrObject == node.getParentOfType<KtClassOrObject>(true))
                return storage(target)
            if (target.hasModifier(KtTokens.PRIVATE_KEYWORD)) return targetName(target)
        }
        if (target is KtParameter && target.hasValOrVar() && target.hasModifier(KtTokens.PRIVATE_KEYWORD))
            return targetName(target)
        if (target is KtEnumEntry) return target.name
        if (target is KtClass) return className(target)
        if (target == null && out.target(node) == null) {
            val name = node.getReferencedName()
            val type = node.containingKtFile.importedClassifier(name, types)
            if (type != null) return className(type)
        }
        return null
    }

    private fun args(node: KtCallExpression, owner: KtModifierListOwner, params: List<KtParameter>): String {
        var positional = 0
        return node.valueArguments
            .mapIndexed { index, arg ->
                val key = arg.getArgumentName()?.asName?.asString()
                val p =
                    when {
                        key != null -> params.find { it.name == key }
                        arg is KtLambdaArgument -> params.lastOrNull()
                        else -> params.getOrNull(index)
                    } ?: out.unsupported(node, "missing resolved parameter")
                val label =
                    if (named(owner, p)) "${targetName(p)}: "
                    else {
                        if (params.indexOf(p) != positional++) out.unsupported(node, "reordered positional argument")
                        ""
                    }
                label + out.expr(arg.getArgumentExpression()!!)
            }
            .joinToString()
    }

    internal fun typeArgs(node: KtCallExpression) =
        node.typeArguments
            .takeIf { it.isNotEmpty() }
            ?.joinToString(", ", "<", ">") { sourceType(it.typeReference!!) }
            .orEmpty()

    internal fun klassOf(call: KtCallExpression): KtClass? {
        val decl = bound(call)
        if (decl is KtNamedFunction) return null
        if (decl is KtConstructor<*>) return decl.getContainingClassOrObject() as? KtClass
        if (decl is KtClass) return decl
        val resolved = site(call)
        val type = resolved?.result as? ClassType ?: return null
        if (resolved.callable != type.classifier.key &&
            call.calleeExpression?.text != type.classifier.key.substringAfterLast('.'))
            return null
        return types[type.classifier.key]
    }

    internal fun call(node: KtCallExpression): String? {
        val bound = bound(node)
        val name = node.calleeExpression?.text ?: return null
        val owner = klassOf(node)
        if (owner != null && (regularOrHeader(owner))) {
            val private =
                if (!header(owner.containingKtFile) &&
                    owner.primaryConstructor?.hasModifier(KtTokens.PRIVATE_KEYWORD) == true)
                    "._"
                else ""
            val const = if (inConstant && owner.has("DartConst")) "const " else ""
            return "$const${className(owner)}${typeArgs(node)}$private(${args(node,owner,owner.primaryConstructorParameters)})"
        }
        if (bound is KtNamedFunction) {
            val target = out.symbol(out.span(bound)) ?: targetName(bound)
            val const = if (inConstant && bound.has("DartConst")) "const " else ""
            return invoke(node, bound, const + (if (bound.isTopLevel) prefix(bound) else "") + target)
        }
        return bodies.freeCall(node, name)
    }

    private fun regularOrHeader(owner: KtClass) = header(owner.containingKtFile) || regular(owner)

    internal fun invoke(node: KtCallExpression, fn: KtNamedFunction, target: String, receiver: String = ""): String {
        use(fn)
        out.content(fn)?.let { spec ->
            val path = spec.target
            val constructor = prefix(fn) + path.substringBefore('.') + typeArgs(node) + path.removePrefix(path.substringBefore('.'))
            return requireNotNull(out.ui).compose(spec.bind(out, node, fn), constructor)
        }
        val method = if (fn.hasModifier(KtTokens.SUSPEND_KEYWORD)) "await " else ""
        val all by lazy { args(node, fn, fn.valueParameters) }
        if (fn.containingKtFile.name == "sdk/Interop.kt") {
            when (fn.name) {
                "rethrowError" -> return "rethrow"
                "future",
                "launch" -> {
                    val block =
                        node.valueArguments.single().getArgumentExpression() as? KtLambdaExpression
                            ?: out.unsupported(node, "expected an async block")
                    val callback = "(${bodies.lambda(block,if (fn.name == "launch") false else null,async=true)})()"
                    return if (fn.name == "launch") "${asyncImport()}unawaited($callback)" else callback
                }
                "completed" -> return "Future${typeArgs(node)}.value($all)"
                "completedVoid" -> return "Future<void>.value()"
                "await" -> return "(await ${receiver.removeSuffix(".")})"
                "chain" -> return "$receiver" + "then${typeArgs(node)}($all)"
            }
        }
        // In Dart the type application belongs to the class of a named constructor.
        val call = if (header(fn.containingKtFile) && fn.has("DartFactory") && receiver.endsWith("."))
            receiver.dropLast(1) + typeArgs(node) + "." + target + "(" + all + ")"
        else receiver + target + typeArgs(node) + "(" + all + ")"
        return if (method.isEmpty()) call else "(await $call)"
    }

    fun expression(expr: KtExpression) = bodies.expression(expr)

    fun statement(expr: KtExpression) = bodies.statement(expr)
}
