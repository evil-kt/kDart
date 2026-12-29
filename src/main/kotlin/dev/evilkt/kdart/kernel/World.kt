package dev.evilkt.kdart.kernel

import dev.evilkt.kdart.kernel.Kind.*

internal val kotlinBuiltins =
    mapOf(
        "kotlin.Any" to "Object",
        "kotlin.Throwable" to "Object",
        "kotlin.Boolean" to "bool",
        "kotlin.String" to "String",
        "kotlin.Char" to "String",
        "kotlin.Int" to "int",
        "kotlin.Long" to "int",
        "kotlin.Short" to "int",
        "kotlin.Byte" to "int",
        "kotlin.Double" to "double",
        "kotlin.Float" to "double",
        "kotlin.Number" to "num",
        "kotlin.Exception" to "Exception",
        "java.lang.Exception" to "Exception",
        "kotlin.collections.List" to "List",
        "kotlin.collections.MutableList" to "List",
        "kotlin.collections.Map" to "Map",
        "kotlin.collections.MutableMap" to "Map",
        "kotlin.collections.Map.Entry" to "MapEntry",
        "kotlin.collections.MutableMap.MutableEntry" to "MapEntry",
        "kotlin.collections.Set" to "Set",
        "kotlin.collections.MutableSet" to "Set",
        "kotlin.collections.Iterable" to "Iterable",
        "kotlin.collections.Collection" to "Iterable",
        "kotlin.collections.MutableCollection" to "Iterable")

/**
 * One target, one canonical graph. The same semantic module can be linked with the VM, Flutter or JavaScript platform
 * without re-running K2.
 */
internal class World(val program: Program, val host: KernelReader) {
    val scope = KernelScope(host)
    val libraries = linkedMapOf<String, Node>()
    val definitions = program.activeFiles.flatMap { it.declarations }
    val sources = program.activeFiles.map { KernelSource.fromText(it.uri, it.text, program.uri(it.unit)) }
    val aliases = definitions.filter { it.op == "alias" }.associateBy { library(it.file.unit).child(it.name) }
    val classes = linkedMapOf<Declaration, Node>()
    val backed = mutableMapOf<Ref, MutableMap<String, String>>()
    val js = linkedMapOf<Ref, String>()
    private var forward: MutableMap<String, Int>? = null
    private var forwardStart = 0
    val imports = linkedMapOf<String, List<String>>()
    val calls = mutableListOf<Map<String, Any>>()
    val implemented = linkedMapOf<Ref, Declaration>()
    val applicationMembers = mutableMapOf<String, MutableList<Node>>()

    fun library(name: String): Ref =
        when {
            name in program.binary.uris -> Ref(program.binary.uris.getValue(name))
            name in program.units -> Ref(program.uri(name))
            name.contains(':') -> Ref(name)
            else -> Ref(program.prefix + name + ".dart")
        }

    fun classifier(ref: Ref, name: String) = scope.klass(ref, name)

    fun resolve(symbol: Json) = Ref(program.symbolUri(symbol))

    fun classOf(d: Declaration) = classes.getValue(d)

    fun owner(d: Declaration) = d.owner?.let { classOf(it) } ?: libraries.getValue(d.file.unit)

    fun memberOwner(m: Node): Node? {
        val parent = m.ref().parent!!
        val category = if (parent.name.startsWith('@')) parent else parent.parent!!
        val owner = category.parent!!
        return if (owner.parent == null) null else scope.resolve(owner)
    }

    fun type(json: Json): Node {
        val id = json.name
        val nullable = json.flag("nullable")
        json.opt("parameter")?.let {
            return node(
                TypeParameterType,
                "index" to it.number("index"),
                "nullability" to if (nullable) NULLABLE else if (it.flag("nonNull")) NON_NULL else 0)
        }
        val n = if (nullable) NULLABLE else NON_NULL
        val args = json.list("args").map(::type)
        if (id == "kotlin.Nothing") return if (nullable) nullType else neverType
        if (id == "kotlin.Unit") return voidType
        if (id.startsWith("kotlin.Function") || id.startsWith("kotlin.coroutines.SuspendFunction"))
            return functionType(args.dropLast(1), args.last(), n)
        if (id == "kdart.Future") return interfaceType(async.child("Future"), args, n)
        kotlinBuiltins[id]?.let {
            return interfaceType(core.child(it), args, n)
        }
        if (id.startsWith("dart.") && !program.types.has(id) && library(id.split('.')[1]) !in host.libraries && forward != null) {
            val params = requireNotNull(forward)
            require(args.isEmpty()) { "Open Dart classifier $id cannot have type arguments" }
            val slot = params.getOrPut(id) { forwardStart + params.size }
            return node(TypeParameterType, "index" to slot, "nullability" to if (nullable) NULLABLE else NON_NULL)
        }
        val symbol = program.types.opt(id)
        val c =
            when {
                id.startsWith("dart.") && symbol == null -> classifier(library(id.split('.')[1]), id.substringAfterLast('.'))
                id == "KMutableProperty0" || id == "KProperty0" -> classifier(library("kdart_properties"), id)
                symbol != null -> {
                    val owner = resolve(symbol)
                    aliases[owner.child(symbol.name)]?.let {
                        val base = type(it.header.type)
                        return if (nullable) base.nullable() else base
                    }
                    classifier(owner, symbol.name)
                }
                id.startsWith("kflutter.") -> classifier(library("kflutter"), id.substringAfterLast('.'))
                else -> {
                    val name = id.substringAfterLast('.')
                    val entry =
                        definitions.singleOrNull { it.name == name && it.op in setOf("class", "enum") }
                            ?: error("Unmapped type $id")
                    classOf(entry)
                }
            }
        require(c.parameters.size == args.size) { "Expected ${c.parameters.size} arguments for ${c.ref()}, got $args" }
        if (c.kind == ExtensionTypeDeclaration) {
            var rep = c.child("representation").substitute(args)
            if (rep.kind == ExtensionType) rep = rep.child("erasure")
            return node(
                ExtensionType,
                "ref" to c.ref(),
                "nullability" to n,
                "types" to args,
                "erasure" to if (nullable) rep.nullable() else rep)
        }
        return interfaceType(c.ref(), args, n)
    }

    fun typeParameters(d: Declaration): List<Node> {
        val variables = d.header.list("typeParameters")
        val count = variables.size + (d.owner?.header?.list("typeParameters")?.size ?: 0)
        return variables.map { p ->
            val bound = type(p.child("bound"))
            val defaultType =
                if (bound.sameType(objectNullable)) dynamicType else bound.substitute(List(count) { dynamicType })
            node(TypeParameter, "name" to p.name, "variance" to 4, "bound" to bound, "default" to defaultType)
        }
    }

    fun signature(params: List<Json>, result: Node, async: Boolean, at: Int, end: Int, offset: (Int) -> Int): Node {
        val pos = mutableListOf<Node>()
        val named = mutableListOf<Node>()
        var optional = false
        var required = 0
        val used = mutableSetOf<String>()
        for ((i, p) in params.withIndex()) {
            val def = p.opt("default")?.let { constant(it, offset(i)) }
            val isNamed = p.flag("named")
            require(used.add(p.name)) { "Duplicate argument ${p.name}" }
            if (isNamed) require(!optional) { "Cannot mix optional positional and named parameters" }
            else {
                require(named.isEmpty() && (!optional || def != null)) {
                    "Required argument after optional or named parameter"
                }
                if (def == null) required++ else optional = true
            }
            val flags =
                (if (p.flag("field")) Param.INITIALIZER else Param.FINAL) or
                    (if (def != null) Param.DEFAULT else if (isNamed) Param.REQUIRED else 0)
            val param =
                node(
                    if (isNamed) NamedParameter else PositionalParameter,
                    "at" to offset(i),
                    "flags" to flags,
                    "name" to p.name,
                    "type" to type(p.type),
                    "initializer" to def)
            if (isNamed) named.add(param) else pos.add(param)
        }
        return function(pos, named, required, result, async, at, end)
    }

    fun signature(f: Json): Node {
        val args = f.list("params")
        return signature(args, type(f.type), f.flag("async"), f.number("offset", f.at), f.number("end") - 1) { args[it].at }
    }

    fun mark(n: Node, d: Declaration) {
        require(implemented.put(n.ref(), d) == null) { "Duplicate body for ${n.ref()}" }
    }

    fun build(cache: IncrementalKernel? = null) {
        allocateLibraries(definitions.filter { it.op == "class" || it.op == "enum" })
        for (d in definitions) d.located { declare(d) }
        cache?.bindConstants(this)
        fun lower(d: Declaration) {
            d.located {
                if (cache == null) implement(d) else cache.implement(this, d) { implement(d) }
            }
            d.members.forEach(::lower)
        }
        definitions.forEach(::lower)
    }

    /**
     * During a real import cycle the CFE has not created the classes of the importing Dart library. Use structural type
     * parameters as explicit forward references. The linker checks every instantiation against the resolved nominal type
     * before removing the temporary type arguments.
     */
    fun importSurface(): List<Node> {
        val declared = definitions.associateBy { it.file.unit to it.name }
        val visiting = mutableSetOf<String>()
        val closed = definitions.filter { it.op == "class" || it.op == "enum" }.toMutableSet()
        fun known(j: Json, allowForward: Boolean = false): Boolean {
            if (!j.list("args").all { known(it, allowForward) }) return false
            if (j.has("parameter")) return true
            val id = j.name
            if (id.startsWith("dart.") && !program.types.has(id)) return library(id.split('.')[1]) in host.libraries || allowForward
            if (id == "KMutableProperty0" || id == "KProperty0") return library("kdart_properties") in host.libraries
            if (id.startsWith("kotlin.") || id == "kdart.Future" || id in kotlinBuiltins) return true
            val symbol = program.types.opt(id) ?: return false
            if (symbol.has("library")) return resolve(symbol) in host.libraries
            val target = declared[symbol.text("unit") to symbol.name] ?: return false
            if (target in closed) return true
            if (!visiting.add(id)) return false
            try {
                return target.op == "alias" && known(target.header.type, allowForward)
            } finally {
                visiting.remove(id)
            }
        }
        fun available(d: Declaration, allowForward: Boolean = false): Boolean {
            val h = d.header
            val signature =
                listOfNotNull(h.opt("type"), h.opt("parent")) +
                    h.list("interfaces") +
                    h.list("mixins") +
                    h.list("typeParameters").map { it.child("bound") } +
                    d.params.map { it.type }
            return signature.all { known(it, allowForward) } && d.members.all { available(it) }
        }
        // Compute a closed set of class shapes. Cycles among Kotlin classes
        // are fine, unavailable SDK or Dart parents must be resolved first.
        while (closed.removeAll { !available(it) }) {
            /* propagate missing signature dependencies */
        }
        allocateLibraries(closed)
        for (d in definitions) {
            if (d in closed || ((d.op == "alias" || d.op == "property") && available(d))) {
                d.located { declare(d) }
            }
        }
        for (d in definitions) {
            if (d.op != "function" || d.name.startsWith('_') || d.header.has("js") || !available(d, true)) continue
            d.located {
                val params = linkedMapOf<String, Int>()
                forward = params
                forwardStart = d.header.list("typeParameters").size
                try {
                    declare(d)
                } finally {
                    forward = null
                }
                val member = applicationMembers.getValue(d.key).single()
                member.addFlag(Method.EXTERNAL)
                if (params.isNotEmpty()) {
                    member.function["parameters"] =
                        member.function.parameters +
                            params.values.map {
                                node(
                                    TypeParameter,
                                    "name" to "T$it",
                                    "variance" to 4,
                                    "bound" to objectType,
                                    "default" to objectType)
                            }
                    imports[member.ref().toString()] = List(forwardStart) { "" } + params.keys.toList()
                }
            }
        }
        for (m in applicationMembers.values.flatten()) {
            if (m.kind == Procedure && !m.flag(Method.ABSTRACT)) m.addFlag(Method.EXTERNAL)
        }
        return libraries.values.toList()
    }

    private fun allocateLibraries(declarations: Collection<Declaration>) {
        val units = program.activeUnits
        for (unit in units) {
            val uri = library(unit)
            val file = program.activeFiles.first { it.unit == unit }
            val lib =
                node(
                    Library,
                    "ref" to uri,
                    "flags" to 4,
                    "uri" to file.uri,
                    "major" to 3,
                    "minor" to program.target.number("languageMinor", 13))
            libraries[unit] = lib
            scope.register(lib)
        }
        // Every class is resolvable before the first parameter type is bound.
        for (d in declarations) d.located {
            val lib = owner(d)
            val cls =
                node(
                    Class,
                    "ref" to lib.ref().child(d.name),
                    "name" to d.name,
                    "parameters" to d.header.list("typeParameters").map { Node(TypeParameter) },
                    "uri" to d.file.uri,
                    "at" to d.offset,
                    "start" to d.start,
                    "end" to d.end)
            classes[d] = cls
            add(lib, cls)
        }
        for ((unit, lib) in libraries) {
            val imports = linkedSetOf(core)
            for (uri in program.imports[unit].orEmpty()) {
                val ref = Ref(uri)
                if (ref in host.libraries || ref in libraries.values.map { it.ref() }) imports.add(ref)
            }
            for (key in program.bindings.keys) {
                val ref = library(key)
                if (ref in host.libraries && (key != "kflutter" || unit in setOf("kotlin", "main"))) imports.add(ref)
            }
            lib["dependencies"] = imports.filterNot { it == lib.ref() }.map { node(Dependency, "target" to it) }
            if (unit in program.usesProperties && library("kdart_properties") in host.libraries) {
                val runtime = library("kdart_properties")
                lib.append("dependencies", node(Dependency, "target" to runtime, "flags" to 1))
                lib["exports"] =
                    scope.library(runtime).nodes("classes").filterNot { it.name.startsWith('_') }.map { it.ref() }
            }
        }
        for ((d, c) in classes) d.located { c["parameters"] = typeParameters(d) }
        for ((d, c) in classes) d.located { declareHierarchy(d, c) }
    }

    fun add(owner: Node, n: Node) {
        scope.define(n)
        val key =
            when (n.kind) {
                Class -> "classes"
                Typedef -> "typedefs"
                Field -> "fields"
                Procedure -> "procedures"
                Constructor -> "constructors"
                else -> error("Not a declaration $n")
            }
        owner.append(key, n)
    }

    fun bind(d: Declaration, n: Node) {
        add(owner(d), n)
        applicationMembers.getOrPut(d.key) { mutableListOf() }.add(n)
    }
}

internal fun Node.append(key: String, value: Node) {
    @Suppress("UNCHECKED_CAST") val items = this[key] as? MutableList<Node> ?: mutableListOf<Node>().also { this[key] = it }
    items.add(value)
}

internal fun function(
    pos: List<Node>,
    named: List<Node>,
    required: Int,
    result: Node,
    suspend: Boolean,
    at: Int,
    end: Int
): Node =
    node(
        FunctionNode,
        "at" to at,
        "end" to end,
        "async" to if (suspend) 2 else 0,
        "dartAsync" to if (suspend) 2 else 0,
        "count" to pos.size + named.size,
        "required" to required,
        "positional" to pos,
        "named" to named,
        "result" to if (suspend) future(result) else result,
        "emitted" to result.takeIf { suspend })

internal fun arguments(
    pos: List<Node> = emptyList(),
    named: Map<String, Node> = emptyMap(),
    types: List<Node> = emptyList()
) =
    node(
        Arguments,
        "count" to pos.size + named.size,
        "types" to types,
        "positional" to pos,
        "named" to named.map { (key, v) -> node(NamedExpression, "name" to key, "value" to v) })

internal fun nameOf(name: String, owner: Ref) = DartName(name, owner.library.takeIf { name.startsWith('_') })

internal fun variableGet(variable: Node, at: Int = -1) = node(VariableGet, "variable" to variable, "at" to at)

internal fun statement(expr: Node) = node(ExpressionStatement, "expression" to expr)

internal fun returnValue(expr: Node, at: Int = -1) = node(ReturnStatement, "at" to at, "expression" to expr)

internal fun intLiteral(i: Long, at: Int = -1): Node =
    when (i) {
        in 0..0x3fffffffL -> node(PositiveIntLiteral, "at" to at, "value" to i.toInt())
        in -0x3fffffffL..-1L -> node(NegativeIntLiteral, "at" to at, "value" to (-i).toInt())
        else -> node(BigIntLiteral, "at" to at, "value" to i.toString())
    }
