package dev.evilkt.kdart

import com.google.gson.JsonObject
import dev.evilkt.kmr.compiler.ContentKind
import dev.evilkt.kmr.compiler.ContentShape
import dev.evilkt.kmr.compiler.ContentSlot
import dev.evilkt.kmr.jvm.suppliedArguments
import org.jetbrains.kotlin.psi.*

/** Kotlin view of a real constructor. The original callable remains available
 * to plain Dart callers, and both views lower to the same Dart symbol. */
internal class WidgetContent(val data: JsonObject) {
    private fun text(key: String) = data[key].asString
    val id = text("id")
    val target = text("target")
    private val blockName = text("blockName")
    private val params = data["params"].asJsonObject.entrySet().associate { it.key to it.value.asString }
    val shape = ContentShape(data.getAsJsonArray("slots").map { raw ->
        val slot = raw.asJsonObject
        ContentSlot(slot["name"].asString, ContentKind.valueOf(slot["kind"].asString),
            slot["type"].asString, slot["required"].asBoolean, slot["args"].asJsonArray.map { it.asString },
            slot["position"]?.asInt)
    }, setOf("child", "children"))
    private val scope = text("scope")
    private val scopeName = text("scopeName")
    val scopeId = id.substringBeforeLast('.') + "." + scopeName
    val parent = WidgetParent.of(scope)

    private fun block(slot: ContentSlot<String>): String {
        val receiver = if (slot.kind == ContentKind.MANY) scope else "UiScope"
        val result = if (slot.kind == ContentKind.MANY) "Unit" else slot.element
        return "kflutter.$receiver.(${slot.parameters.joinToString()}) -> $result"
    }

    fun scopeHeader(): String = if (shape.direct != null) "" else buildString {
        appendLine("@kflutter.UiDsl interface $scopeName${text("vars")} {")
        for (slot in shape.named.values)
            appendLine("    fun `${slot.name}`(content: ${block(slot)})")
        appendLine("}")
    }

    fun header(): String {
        val direct = shape.direct
        val input = direct?.let(::block) ?: "$scopeName${text("generics")}.() -> Unit"
        val args = params.filterKeys { key ->
            key != direct?.name && shape.named[key]?.required != true
        }.values + "$blockName: $input"
        val top = data["top"].asBoolean
        val prefix = if (top) "external " else "@kdart.DartFactory "
        // A receiver overload wins inside ui while plain Kotlin keeps the
        // original trailing callback. Explicit content also works outside ui.
        val extension = top && direct?.kind == ContentKind.BUILDER && !data["explicitContent"].asBoolean
        val receiver = if (extension) "kflutter.UiScope." else ""
        val signature = "fun ${text("vars")} $receiver`${text("name")}`(${args.joinToString()}): ${text("type")}"
        return "@kdart.DartContent(\"$id\") $prefix$signature" + if (top) "" else " = TODO()"
    }

    fun isContentArgument(name: String) = name == blockName

    fun bind(model: DartSourceModel, call: KtCallExpression, fn: KtNamedFunction): ContentInvocation {
        val args = call.suppliedArguments(fn)
        val content = args[blockName] as? KtLambdaExpression ?: model.unsupported(call, "expected a literal content block")
        val direct = shape.direct
        val blocks = if (direct != null) listOf(direct.name to content) else content.bodyExpression!!.statements.map { stmt ->
            val slot = stmt as? KtCallExpression ?: model.unsupported(stmt, "expected a named slot of $target")
            val name = (slot.calleeExpression as? KtNameReferenceExpression)?.getReferencedName()
            val resolved = model.callAt(slot)?.callable
            if (name == null || resolved != "$scopeId.$name")
                model.unsupported(stmt, "expected a named slot of $target, found $resolved")
            val lambda = slot.valueArguments.singleOrNull()?.getArgumentExpression() as? KtLambdaExpression
                ?: model.unsupported(stmt, "expected a literal block for $name")
            name to lambda
        }
        val ordinary = args.filterKeys { it != blockName }.map { (name, value) ->
            val parameter = fn.valueParameters.first { it.name == name }
            name.takeIf { parameter.flag("DartNamed") } to value
        }
        val bound = try {
            shape.bind(args.keys - blockName, blocks)
        } catch (e: IllegalArgumentException) {
            model.unsupported(content, "$target: ${e.message}")
        }
        return ContentInvocation(call, parent, ordinary, bound.sortedBy { it.first.position ?: Int.MAX_VALUE })
    }
}

internal fun JsonObject.contentTypes(): List<WidgetContent> =
    getAsJsonObject("content")?.entrySet()?.map { WidgetContent(it.value.asJsonObject) }.orEmpty()

internal typealias NativeArg<V> = Pair<String?, V>

/** A list slot owns structural changes (if, for, fragments). Only the outer
 * constructor can rebuild that list without introducing an extra layout node. */
internal class ContentInvocation(
    val site: KtCallExpression,
    val parent: WidgetParent,
    val arguments: List<NativeArg<KtExpression>>,
    val slots: List<Pair<ContentSlot<String>, KtLambdaExpression>>
) {
    fun parameters(model: DartSourceModel, lambda: KtLambdaExpression, expected: Int): List<String> {
        if (!lambda.functionLiteral.hasParameterSpecification() && expected == 1) return listOf("it")
        if (lambda.valueParameters.size != expected) model.unsupported(lambda, "expected $expected builder parameters")
        return lambda.valueParameters.mapIndexed { i, param ->
            if (param.name == "_") "_unused$i" else model.identifier(param, param.name)
        }
    }

    fun <V> render(
        value: (KtExpression) -> V,
        single: (KtLambdaExpression, ContentSlot<String>) -> V,
        collection: (KtLambdaExpression, WidgetParent, (V) -> V) -> V,
        builder: (KtLambdaExpression, ContentSlot<String>) -> V,
        construct: (List<NativeArg<V>>) -> V
    ): V {
        val ordinary = arguments.map { (name, expr) -> name to value(expr) }
        fun lower(index: Int, args: List<NativeArg<V>>): V {
            if (index == slots.size) return construct(args)
            val (slot, lambda) = slots[index]
            fun next(v: V): V {
                val position = slot.position
                val next = if (position == null) args + (slot.name to v)
                    else args.toMutableList().apply { add(position, null to v) }
                return lower(index + 1, next)
            }
            return when (slot.kind) {
                ContentKind.SINGLE -> next(single(lambda, slot))
                ContentKind.MANY -> collection(lambda, parent, ::next)
                ContentKind.BUILDER -> next(builder(lambda, slot))
            }
        }
        return lower(0, ordinary)
    }
}
