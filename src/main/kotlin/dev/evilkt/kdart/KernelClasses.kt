package dev.evilkt.kdart

import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.*

internal class KernelClasses(private val ir: KernelEmitter) {
    fun klass(cls: KtClass): IrNode {
        if (cls.isEnum())
            return ir.node(
                cls,
                "enum",
                "name" to ir.name(cls),
                "values" to cls.declarations.map { ir.name(it as? KtEnumEntry ?: ir.fail(it, "enum member")) })
        if (cls.isData()) ir.fail(cls, "data class")
        val parents = cls.superTypeListEntries
        val base = parents.filterIsInstance<KtSuperTypeCallEntry>().singleOrNull()
        val superType = base?.typeReference?.let(ir.types::source)
        val baseClass = ir.types.classes[superType?.name]
        val superArgs = if (base == null) emptyList() else ir.expressions.arguments(base.valueArguments, baseClass)
        val (mixins, contracts) =
            parents
                .filterNot { it is KtSuperTypeCallEntry }
                .map { ir.types.source(it.typeReference!!) }
                .partition { ir.types.classes[it.name]?.flag("DartMixin") == true }
        val members = mutableListOf<IrNode>()
        val init = mutableListOf<IrNode>()
        for (item in cls.declarations) when (item) {
            is KtNamedFunction -> members.add(ir.function(item))
            is KtProperty -> {
                val field = ir.property(item)
                members.add(field)
                if (item.initializer != null) init += ir.node(item, "init", "name" to field["name"])
            }
            is KtClassInitializer -> init += ir.expressions.statement(item.body!!)
            is KtObjectDeclaration -> {
                if (!item.isCompanion()) ir.fail(item, "object outside companion")
                for (member in item.declarations) when (member) {
                    is KtNamedFunction -> members.add(ir.function(member, static = true))
                    is KtProperty -> members.add(ir.property(member, static = true))
                    else -> ir.fail(member, "companion declaration")
                }
            }
            else -> ir.fail(item, "class member")
        }
        return ir.node(
            cls,
            "class",
            "name" to ir.name(cls),
            "offset" to cls.textOffset,
            "id" to cls.fqName!!.asString(),
            "abstract" to cls.hasModifier(KtTokens.ABSTRACT_KEYWORD),
            "interface" to cls.isInterface(),
            "typeParameters" to ir.types.variables(cls),
            "params" to ir.parameters(cls, cls.primaryConstructorParameters),
            "private" to (cls.primaryConstructor?.hasModifier(KtTokens.PRIVATE_KEYWORD) == true),
            "const" to cls.flag("DartConst"),
            "parent" to superType,
            "superArgs" to superArgs,
            "interfaces" to contracts,
            "mixins" to mixins,
            "members" to members,
            "init" to init)
    }
}
