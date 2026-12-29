package dev.evilkt.kdart.kernel

import dev.evilkt.kdart.kernel.Kind.*

internal fun Declaration.site(n: Node): Node {
    n["uri"] = file.uri
    n["at"] = offset
    if ("start" in n.kind.indexes) n["start"] = start
    if ("end" in n.kind.indexes) n["end"] = end
    return n
}

private fun World.field(d: Declaration, owner: Node, name: String, type: Node, flags: Int, initial: Node? = null): Node {
    val path = owner.ref()
    val mutable = flags and (Storage.FINAL or Storage.CONST) == 0
    val f =
        d.site(
            node(
                Field,
                "name" to nameOf(name, path),
                "ref" to path.member("fields", name),
                "getter" to path.member("getters", name),
                "setter" to if (mutable) path.member("setters", name) else null,
                "type" to type,
                "flags" to flags,
                "initializer" to initial))
    add(owner, f)
    return f
}

private fun procedure(d: Declaration, owner: Node, kind: Int, flags: Int, fn: Node): Node {
    val group =
        when (kind) {
            Method.SETTER -> "setters"
            Method.GETTER -> "getters"
            Method.FACTORY -> "factories"
            else -> "methods"
        }
    return d.site(
        node(
            Procedure,
            "ref" to owner.ref().member(group, d.name),
            "name" to nameOf(d.name, owner.ref()),
            "kind" to kind,
            "flags" to flags,
            "function" to fn))
}

internal fun World.declareHierarchy(d: Declaration, c: Node) {
    val h = d.header
    if (d.op == "enum") {
        c["flags"] = 2
        c["supertype"] = builtin("_Enum")
        return
    }
    val contract = h.flag("interface")
    c["flags"] = (if (contract) 513 else if (h.flag("abstract")) 1 else 0) or (if (h.flag("const")) 32 else 0)
    var parent = h.opt("parent")?.let(::type) ?: objectType
    val interfaces = h.list("interfaces").map(::type).toMutableList()
    if (parent.ref() == core.child("Exception")) {
        interfaces.add(parent)
        parent = objectType
    }
    for (mixin in h.list("mixins")) parent = mixin(d, parent, type(mixin))
    c["supertype"] = parent
    c["interfaces"] = interfaces
}

internal fun World.declare(d: Declaration) {
    val h = d.header
    val owner = owner(d)
    val stat = d.owner == null || h.flag("static")
    val flags = if (stat) Method.STATIC else 0
    when (d.op) {
        "enum" -> enum(d, classOf(d))
        "alias" ->
            bind(
                d,
                d.site(
                    node(
                        Typedef,
                        "name" to d.name,
                        "ref" to owner.ref().child("@typedefs").child(d.name),
                        "type" to type(h.type))))
        "class" -> {
            val cls = classOf(d)
            val ty = cls.thisType()
            if (!h.flag("interface")) {
                val fn = signature(d.params, ty, false, d.offset, d.end, d::parameterOffset)
                fn["thisVariable"] = node(ThisVariable, "flags" to Param.FINAL, "type" to ty)
                fn["body"] = Node(EmptyStatement)
                val key = if (h.flag("private")) "_" else ""
                val ctor =
                    d.site(
                        node(
                            Constructor,
                            "ref" to cls.ref().member("constructors", key),
                            "name" to nameOf(key, cls.ref()),
                            "function" to fn,
                            "flags" to if (h.flag("const")) 1 else 0))
                add(cls, ctor)
                applicationMembers[d.key] = mutableListOf(ctor)
                val vars = fn.vars.associateBy { it.name }
                for ((i, p) in d.params.withIndex()) {
                    if (!p.flag("field")) continue
                    val input = vars.getValue(p.name)
                    val slot = field(d, cls, p.name, input.type, if (p.flag("mutable")) 0 else Storage.FINAL)
                    slot["at"] = d.parameterOffset(i)
                    ctor.append(
                        "initializers",
                        node(
                            FieldInitializer,
                            "at" to d.parameterOffset(i),
                            "synthetic" to 1,
                            "target" to slot.ref(),
                            "value" to variableGet(input, d.parameterOffset(i))))
                }
            }
            d.members.forEach { member -> member.located { declare(member) } }
        }
        "function" -> {
            val fn = signature(d.params, type(h.type), h.flag("async"), d.offset, d.end, d::parameterOffset)
            fn["parameters"] = typeParameters(d)
            val kind = if (h.flag("factory")) Method.FACTORY else Method.NORMAL
            val abstract = d.code("body") == null && !h.has("js")
            if (abstract) require(d.owner != null && !stat && (owner.flag(1))) { "Abstract function in concrete class" }
            if (d.owner != null && !stat) {
                val supertype = owner.child("supertype")
                val base = scope.select(supertype, d.name, owner.ref().library)?.target
                if (base?.kind == Procedure) {
                    for ((i, v) in fn.vars.withIndex()) {
                        val inherited = base.function.vars.getOrNull(i) ?: continue
                        // Covariant parameters are checked by the VM at the dispatch boundary.
                        v["flags"] = v.flags or (inherited.flags and (16 or 128))
                    }
                }
            }
            val proc = procedure(d, owner, kind, flags or (if (abstract) Method.ABSTRACT else 0), fn)
            if (h.has("js")) {
                js[proc.ref()] = h.text("js")
                proc.addFlag(Method.SYNTHETIC)
            }
            bind(d, proc)
        }
        "property" -> {
            val t = type(h.type)
            val abstract = h.flag("abstract")
            when {
                h.flag("const") -> {
                    field(d, owner, d.name, t, Storage.CONST or Storage.STATIC, constant(h.child("value"), d.offset))
                }
                d.code("getter") != null || abstract -> {
                    val fn = function(emptyList(), emptyList(), 0, t, false, d.offset, d.end)
                    val accessFlags = flags or if (abstract) Method.ABSTRACT else 0
                    bind(d, procedure(d, owner, Method.GETTER, accessFlags, fn))
                    if (d.code("setter") != null || (abstract && h.flag("mutable"))) {
                        val parameter = node(PositionalParameter, "name" to "_next", "type" to t, "at" to d.offset)
                        val setter = function(listOf(parameter), emptyList(), 1, voidType, false, d.offset, d.end)
                        bind(d, procedure(d, owner, Method.SETTER, accessFlags, setter))
                    }
                }
                stat -> {
                    val f = field(d, owner, d.name, t, Storage.STATIC or if (h.flag("mutable")) 0 else Storage.FINAL)
                    applicationMembers[d.key] = mutableListOf(f)
                }
                else -> {
                    val storage =
                        if (d.code("lazy") != null)
                            interfaceType(classifier(library("kdart_properties"), "KLazy").ref(), listOf(t))
                        else t
                    field(d, owner, d.storage, storage, Storage.LATE)
                    backed.getOrPut(owner.ref()) { mutableMapOf() }[d.name] = d.storage
                    if (d.storage != d.name)
                        bind(
                            d,
                            procedure(
                                d,
                                owner,
                                Method.GETTER,
                                0,
                                function(emptyList(), emptyList(), 0, t, false, d.offset, d.end)))
                }
            }
        }
        else -> error("Unexpected declaration ${d.op}")
    }
}

internal fun World.implement(d: Declaration) {
    val members = applicationMembers[d.key].orEmpty()
    if (d.op == "class") {
        if (!d.header.flag("interface")) {
            val ctor = members.single()
            val cls = classOf(d)
            val parent = cls.child("supertype").ref()
            val emitter = Body(this, d, ctor)
            emitter.bind(ctor.function)
            val superArgs = d.sequence("superArgs")
            val target = scope.lookup(parent.member("constructors", "")) ?: error("No default constructor for $parent")
            ctor.append(
                "initializers",
                node(
                    SuperInitializer,
                    "at" to d.offset,
                    "target" to target.ref(),
                    "synthetic" to if (superArgs.isEmpty()) 1 else 0,
                    "args" to emitter.args(superArgs)))
            val lines = mutableListOf<Node>()
            val fields = d.members.filter { it.op == "property" }.associateBy { it.name }
            for (prop in fields.values.filter { it.code("lazy") != null }) {
                val callback = emitter.lambda(prop.code("lazy")!!)
                val value =
                    emitter.construct(
                        classifier(library("kdart_properties"), "KLazy"),
                        "",
                        arguments(listOf(callback.e), types = listOf(type(prop.header.type))))
                lines.add(statement(emitter.put(emitter.self(), prop.storage, value).at(prop.offset).e))
            }
            for (init in d.sequence("init")) {
                if (init.op == "init") {
                    val field = fields.getValue(init.name)
                    val value = emitter.value(field.code("value")!!)
                    lines.add(statement(emitter.put(emitter.self(), field.storage, value).at(field.offset).e))
                } else lines.add(emitter.statement(init))
            }
            if (lines.isNotEmpty() || superArgs.isNotEmpty()) {
                ctor.function["body"] = node(Block, "at" to d.start, "end" to d.end, "statements" to lines)
                mark(ctor, d)
            }
        }
        return
    }
    for (member in members) {
        if (member.kind == Typedef || member.kind == Procedure && member.flag(Method.ABSTRACT)) continue
        val b = Body(this, d, member)
        if (member.kind == Field) {
            member["initializer"] = b.value(d.code("value") ?: error("Static field requires an initializer")).e
        } else {
            val fn = member.function
            b.bind(fn)
            val code =
                when {
                    member.isGetter -> d.code("getter")
                    member.isSetter -> d.code("setter")
                    else -> d.code("body")
                }
            fn["body"] =
                when {
                    code != null -> b.block(code)
                    member.ref() in js -> {
                        val value = b.externalJs(js.getValue(member.ref()), fn.result, fn.vars.map { b.local(it) })
                        returnValue(value.e, d.offset)
                    }
                    member.isGetter -> {
                        val result = b.get(b.self(), d.storage)
                        returnValue(
                            (if (d.code("lazy") != null) b.get(result, "value") else result).at(d.offset).e, d.offset)
                    }
                    else -> error("Missing implementation for ${member.ref()}")
                }
        }
        if (member.ref() !in js) mark(member, d)
    }
}

/** Simple enums use the SDK's actual _Enum superclass, including the core-private name field. */
private fun World.enum(d: Declaration, c: Node) {
    val t = interfaceType(c.ref())
    val parent = c.child("supertype").ref()
    val pos =
        listOf("#index" to intType, "#name" to stringType).map { (name, type) ->
            node(PositionalParameter, "name" to name, "type" to type, "at" to d.offset)
        }
    val fn = function(pos, emptyList(), 2, t, false, d.offset, d.end)
    fn["thisVariable"] = node(ThisVariable, "type" to t, "flags" to Param.FINAL)
    fn["body"] = Node(EmptyStatement)
    add(
        c,
        d.site(
            node(
                Constructor,
                "ref" to c.ref().member("constructors", ""),
                "flags" to 5,
                "name" to DartName(""),
                "function" to fn,
                "initializers" to
                    listOf(
                        node(
                            SuperInitializer,
                            "synthetic" to 1,
                            "target" to parent.member("constructors", ""),
                            "args" to arguments(pos.map { variableGet(it, d.offset) }))))))
    fun item(name: String, v: Node) = node(ConstField, "field" to parent.member("fields", name), "value" to v)
    val constants =
        d.header.strings("values").mapIndexed { i, name ->
            val obj =
                node(
                    InstanceConstant,
                    "ref" to c.ref(),
                    "fields" to
                        listOf(
                            item("index", node(IntConstant, "value" to intLiteral(i.toLong()))),
                            item("_name", node(StringConstant, "value" to name))))
            field(d, c, name, t, Storage.CONST or Storage.STATIC or Storage.ENUM, constantExpr(obj, t, d.offset))
            obj
        }
    field(
        d,
        c,
        "values",
        builtin("List", t),
        Storage.CONST or Storage.STATIC,
        constantExpr(node(ListConstant, "type" to t, "entries" to constants), builtin("List", t), d.offset))
    val result =
        node(
            StringConcatenation,
            "at" to d.offset,
            "expressions" to
                listOf(
                    node(StringLiteral, "value" to d.name + ".", "at" to d.offset),
                    node(
                        InstanceGet,
                        "receiver" to Node(ThisExpression),
                        "name" to DartName("_name", core),
                        "type" to stringType,
                        "target" to parent.member("getters", "_name"),
                        "at" to d.offset)))
    val str = function(emptyList(), emptyList(), 0, stringType, false, d.offset, d.end)
    str["body"] = returnValue(result, d.offset)
    add(
        c,
        d.site(
            node(
                Procedure,
                "ref" to c.ref().member("methods", "_enumToString", core),
                "name" to DartName("_enumToString", core),
                "function" to str,
                "flags" to (Method.SUPER or Method.SYNTHETIC))))
}
