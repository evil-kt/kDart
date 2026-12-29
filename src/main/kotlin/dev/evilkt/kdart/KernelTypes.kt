package dev.evilkt.kdart

import dev.evilkt.kmr.jvm.importedClassifier

import dev.evilkt.kmr.type.ClassDeclaration
import dev.evilkt.kmr.type.TypeParameter
import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.*
import org.jetbrains.kotlin.psi.psiUtil.containingClassOrObject

internal data class IrSymbol(
    val name: String,
    val library: String? = null,
    val web: String? = null,
    val unit: String? = null
)

internal fun KtModifierListOwner.flag(id: String) = annotationEntries.any { it.shortName?.asString() == id }

/** Names cross the SDK boundary as qualified identifiers, never expressions or source snippets. */
internal class KernelTypes(private val ir: KernelEmitter) {
    val types = mutableMapOf<String, IrSymbol>()
    val classes = mutableMapOf<String, KtClass>()
    private val headers = mutableMapOf<String, Pair<String, String?>>()
    private val shortcuts = mutableMapOf<String, String>()
    private val bindings =
        ir.model.files
            .filter { it.id.startsWith("bindings/") && it.id != DSL_HEADER }
            .flatMap { file ->
                val library = file.id.substringAfterLast('/').removeSuffix(".kt")
                file.declarations.filterIsInstance<ClassDeclaration>().map { "dart.$library.${it.name}" }
            }
            .toSet()
    val aliases = mutableMapOf<String, KtTypeAlias>()

    fun header(file: KtFile) = file.name in headers || file.name == "sdk/Interop.kt"

    fun register(file: KtFile, sdk: Boolean) {
        val api = file.annotationEntries.singleOrNull { it.shortName?.asString() == "DartApi" }
        if (api != null) {
            val names =
                api.valueArguments.map { argument ->
                    val uri = literal(argument.getArgumentExpression()!!)
                    if (!uri.matches(
                        Regex("""(dart:[a-z0-9_]+|(?:package:)?(?:[A-Za-z0-9_]+/)*[A-Za-z0-9_]+(?:\.g)?\.dart)""")))
                        ir.fail(file, "Invalid Dart import URI '$uri'")
                    uri
                }
            headers[file.name] = names.first() to names.getOrNull(1)
            if (!sdk)
                for (node in file.declarations) {
                    if (node !is KtNamedFunction || !node.hasModifier(KtTokens.EXTERNAL_KEYWORD))
                        ir.fail(node, "DartApi files may contain only external functions")
                    alias(node, "DartName")
                }
        }
        for (node in file.declarations.filterIsInstance<KtNamedDeclaration>()) {
            if (node !is KtClass && node !is KtTypeAlias) continue
            val key = node.fqName!!.asString()
            shortcuts[node.name!!] = key
            if (node is KtClass) classes[key] = node
            if (node is KtTypeAlias) aliases[key] = node
            types[key] = symbol(node)
        }
    }

    fun symbol(node: KtNamedDeclaration): IrSymbol {
        val name = targetName(node)
        val uri = headers[node.containingKtFile.name]
        return if (uri == null) IrSymbol(name, unit = ir.unit(node)) else IrSymbol(name, uri.first, uri.second)
    }

    private fun literal(e: KtExpression): String {
        if (e !is KtStringTemplateExpression || e.entries.any { it !is KtLiteralStringTemplateEntry })
            ir.fail(e, "expected a literal identifier or URI")
        return e.entries.joinToString("") { it.text }
    }

    fun alias(node: KtNamedDeclaration, id: String): String? {
        val tag = node.annotationEntries.singleOrNull { it.shortName?.asString() == id } ?: return null
        val name = literal(tag.valueArguments.single().getArgumentExpression()!!)
        if (!name.matches(Regex("""[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)*""")))
            ir.fail(node, "$id requires a qualified name")
        return name
    }

    fun targetName(node: KtNamedDeclaration): String {
        alias(node, "DartName")?.let {
            return it
        }
        val name = ir.identifier(node, node.name)
        if (header(node.containingKtFile) || name.startsWith("_")) return name
        if (node.hasModifier(KtTokens.PRIVATE_KEYWORD) ||
            node.hasModifier(KtTokens.INTERNAL_KEYWORD) && node.parent is KtFile)
            return "_$name"
        return name
    }

    fun classFor(e: KtNameReferenceExpression): KtClass? =
        e.containingKtFile.importedClassifier(e.getReferencedName(), classes)

    fun classType(node: KtClass, arguments: List<IrType> = emptyList()) = IrType(node.fqName!!.asString(), arguments)

    private fun importedType(site: KtUserType, name: String): String? {
        fun known(fqName: String) = fqName in types || fqName in bindings
        val explicit = site.qualifier?.let { "${it.text}.$name" }
        if (explicit != null && known(explicit)) return explicit
        val imports = site.containingKtFile.importDirectives
        for (directive in imports) {
            if (directive.importedName?.asString() != name) continue
            val full = directive.importedFqName?.asString() ?: continue
            if (known(full)) return full
        }
        val local = "${site.containingKtFile.packageFqName.asString()}.$name"
        if (known(local)) return local
        val candidates = imports.filter { it.isAllUnder }.map { "${it.importedFqName?.asString()}.$name" }.filter(::known)
        return candidates.distinct().singleOrNull()
    }

    // Kernel addresses type parameters by their depth in the enclosing
    // declaration. FIR references the owner symbol, including private methods.
    private fun parameters(element: KtElement): List<Pair<KtTypeParameterListOwner, KtTypeParameter>> =
        generateSequence<PsiElement>(element) { it.parent }
            .takeWhile { it !is KtFile }
            .filterIsInstance<KtTypeParameterListOwner>()
            .filter { it is KtClass || it is KtNamedFunction }
            .toList()
            .asReversed()
            .flatMap { owner -> owner.typeParameters.map { owner to it } }

    private fun bound(owner: KtTypeParameterListOwner, p: KtTypeParameter): KtTypeReference? {
        val bounds =
            listOfNotNull(p.extendsBound) +
                owner.typeConstraints
                    .filter { it.subjectTypeParameterName?.getReferencedName() == p.name }
                    .mapNotNull { it.boundTypeReference }
        if (bounds.size > 1) ir.fail(p, "multiple type parameter bounds")
        return bounds.singleOrNull()
    }

    fun variables(owner: KtTypeParameterListOwner): List<IrNode>? =
        owner.typeParameters
            .takeIf { it.isNotEmpty() }
            ?.map { p ->
                if (p.hasModifier(KtTokens.REIFIED_KEYWORD)) ir.fail(p, "reified type parameter")
                if (p.hasModifier(KtTokens.IN_KEYWORD) || p.hasModifier(KtTokens.OUT_KEYWORD))
                    ir.fail(p, "declaration-site variance")
                mapOf(
                    "name" to p.name!!,
                    "bound" to (bound(owner, p)?.let(::source) ?: IrType("kotlin.Any", nullable = true)))
            }

    private fun parameterType(params: List<Pair<KtTypeParameterListOwner, KtTypeParameter>>, index: Int): IrType {
        val (owner, p) = params[index]
        val type = bound(owner, p)?.typeElement
        val nonNull =
            type != null &&
                type !is KtNullableType &&
                !(type is KtUserType && params.any { it.second.name == type.referencedName })
        return IrType(p.name!!, parameter = IrVariable(index, nonNull))
    }

    fun variable(element: KtElement, t: TypeParameter): IrType {
        val origin = ir.model.origins[t.owner]
        val params = parameters(element)
        val index = params.indexOfFirst { (owner, p) ->
            ir.span(owner) == origin && owner.typeParameters.getOrNull(t.index) == p
        }
        if (index < 0) ir.fail(element, "unbound type parameter $t")
        return parameterType(params, index)
    }

    fun source(ref: KtTypeReference): IrType {
        fun render(t: KtTypeElement?): IrType {
            return when (t) {
                is KtNullableType -> render(t.innerType!!).copy(nullable = true)
                is KtFunctionType ->
                    IrType(
                        "kotlin.Function${t.parameters.size}",
                        t.parameters.map { source(it.typeReference!!) } + source(t.returnTypeReference!!))
                is KtUserType -> {
                    val n = t.referencedName!!
                    if (t.qualifier == null) {
                        val params = parameters(ref)
                        val index = params.indexOfLast { it.second.name == n }
                        if (index >= 0) return parameterType(params, index)
                    }
                    val args =
                        t.typeArguments.map { arg ->
                            arg.typeReference?.let(::source) ?: IrType("kotlin.Any", nullable = true)
                        }
                    val id =
                        when (n) {
                            "Int",
                            "Long",
                            "Byte",
                            "Short",
                            "Any",
                            "Number",
                            "Double",
                            "Boolean",
                            "String",
                            "Unit",
                            "Nothing",
                            "Float",
                            "Char",
                            "Throwable",
                            "Exception" -> "kotlin.$n"
                            "MutableList",
                            "List",
                            "Map",
                            "Iterable",
                            "Set",
                            "MutableMap",
                            "MutableSet" -> "kotlin.collections.$n"
                            "Future" -> "kdart.Future"
                            "KMutableProperty0",
                            "KProperty0" -> n
                            "EnvironmentKey" -> "dart.kflutter.KEnvironmentKey"
                            else -> importedType(t, n) ?: shortcuts[n] ?: ir.fail(ref, "unmapped type reference $n")
                        }
                    IrType(id, args)
                }
                else -> ir.fail(ref, "unknown type reference ${ref.text}")
            }
        }
        return render(ref.typeElement)
    }

    fun inherited(fn: KtNamedFunction): KtNamedFunction? {
        if (!fn.hasModifier(KtTokens.OVERRIDE_KEYWORD)) return null
        val owner = fn.containingClassOrObject ?: return null
        for (entry in owner.superTypeListEntries) {
            val cls = classes[source(entry.typeReference!!).name] ?: continue
            if (header(cls.containingKtFile)) continue
            val match =
                cls.declarations.filterIsInstance<KtNamedFunction>().singleOrNull {
                    it.name == fn.name && it.valueParameters.size == fn.valueParameters.size
                }
            if (match != null) return match
        }
        return null
    }
}
