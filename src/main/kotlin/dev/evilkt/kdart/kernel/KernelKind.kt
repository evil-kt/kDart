package dev.evilkt.kdart.kernel

/**
 * Dart Kernel binary format 141. The same ordered fields drive reading, writing and traversal. Non-tagged records have a
 * negative tag. Constant tags are in a separate namespace (256 + the wire value).
 *
 * b byte, u UInt30, o source offset, f Float64, s string, p source URI, n Dart name, r canonical reference, z nullable
 * reference, c constant, v variable use, l label, x tagged tree, t inline string. * lists and ? optionals are length- and
 * presence-prefixed respectively. @ means at:o.
 */
enum class Kind(val tag: Int, shape: String = "") {
    Library(
        -1,
        "flags:b major:u minor:u ref:r name:s uri:p problems:*t annotations:*x dependencies:*Dependency exports:*r parts:*Part typedefs:*Typedef classes:*x extensions:*x extensionTypes:*x fields:*x procedures:*x"),
    Dependency(-1, "@ flags:b annotations:*x target:r prefix:s combinators:*Combinator"),
    Combinator(-1, "show:b names:*s"),
    Part(-1, "annotations:*x part:s uri:p"),
    Typedef(-1, "ref:r uri:p @ name:s annotations:*x parameters:*TypeParameter type:x"),
    TypeParameter(-1, "flags:b annotations:*x variance:b name:s bound:x default:x"),
    NamedType(-1, "name:s type:x flags:b"),
    Descriptor(-1, "name:n kind:b flags:b target:z tearOff:z"),
    Arguments(-1, "count:u types:*x positional:*x named:*NamedExpression"),
    NamedExpression(-1, "name:s value:x"),
    MapEntry(-1, "key:x value:x"),
    FieldValue(-1, "field:r value:x"),
    Redirect(-1, "target:z types:?*x error:?s"),
    Context(-1, "capture:b variables:*v"),
    Catch(-1, "@ contexts:u guard:x exception:?x stackTrace:?x body:x scope:?*Context"),
    SwitchCase(-1, "@ expressions:*SwitchValue default:b body:x"),
    SwitchValue(-1, "@ value:x"),
    PatternCase(-1, "declarations:*x guards:*GuardAt flags:b body:x"),
    GuardAt(-1, "@ guard:Guard"),
    Guard(-1, "pattern:x guard:?x"),
    SwitchExpressionCase(-1, "@ guard:Guard value:x"),
    Class(
        2,
        "ref:r uri:p start:o @ end:o flags:u name:s annotations:*x parameters:*TypeParameter supertype:?x mixin:?x interfaces:*x fields:*x constructors:*x procedures:*x"),
    FunctionNode(
        3,
        "@ end:o async:b dartAsync:b contexts:u parameters:*TypeParameter thisVariable:?x count:u required:u positional:*x named:*x result:x emitted:?x redirect:?Redirect body:?x scope:?*Context captures:?*u"),
    Field(
        4,
        "ref:r getter:r setter:z uri:p @ end:o flags:u name:n contexts:u annotations:*x type:x thisVariable:?x initializer:?x scope:?*Context"),
    Constructor(5, "ref:r uri:p start:o @ end:o flags:b name:n annotations:*x function:x initializers:*x"),
    Procedure(
        6, "ref:r uri:p start:o @ end:o kind:b stubKind:b flags:u name:n annotations:*x stub:z signature:?x function:x"),
    InvalidInitializer(7, "@ message:s flags:b"),
    FieldInitializer(8, "@ synthetic:b target:r value:x"),
    SuperInitializer(9, "@ synthetic:b target:r args:Arguments"),
    RedirectingInitializer(10, "@ target:r args:Arguments"),
    LocalInitializer(11, "@ variable:x"),
    AssertInitializer(12, "@ statement:x"),
    CheckLibraryIsLoaded(13, "@ dependency:u"),
    LoadLibrary(14, "@ dependency:u"),
    EqualsNull(15, "@ expression:x"),
    EqualsCall(16, "@ left:x right:x functionType:x target:r origin:z"),
    StaticTearOff(17, "@ target:r"),
    ConstStaticInvocation(18, "@ target:r args:Arguments"),
    InvalidExpression(19, "@ message:s expression:?x"),
    VariableGet(20, "@ variable:v promoted:?x"),
    VariableSet(21, "@ variable:v value:x"),
    AbstractSuperPropertyGet(22, "@ receiver:x name:n target:r origin:z"),
    AbstractSuperPropertySet(23, "@ receiver:x name:n value:x target:r origin:z"),
    SuperPropertyGet(24, "@ receiver:x name:n target:r origin:z"),
    SuperPropertySet(25, "@ receiver:x name:n value:x target:r origin:z"),
    StaticGet(26, "@ target:r"),
    StaticSet(27, "@ target:r value:x"),
    AbstractSuperMethodInvocation(28, "@ receiver:x name:n args:Arguments target:r origin:z"),
    SuperMethodInvocation(29, "@ receiver:x name:n args:Arguments target:r origin:z"),
    StaticInvocation(30, "@ target:r args:Arguments"),
    ConstructorInvocation(31, "@ target:r args:Arguments"),
    ConstConstructorInvocation(32, "@ target:r args:Arguments"),
    Not(33, "@ operand:x"),
    LogicalExpression(34, "@ left:x operator:b right:x"),
    ConditionalExpression(35, "@ condition:x then:x otherwise:x type:?x"),
    StringConcatenation(36, "@ expressions:*x"),
    IsExpression(37, "@ operand:x type:x"),
    AsExpression(38, "@ flags:b operand:x type:x"),
    StringLiteral(39, "@ value:s"),
    DoubleLiteral(40, "@ value:f"),
    TrueLiteral(41, "@"),
    FalseLiteral(42, "@"),
    NullLiteral(43, "@"),
    SymbolLiteral(44, "@ value:s"),
    TypeLiteral(45, "@ type:x"),
    ThisExpression(46, "@"),
    Rethrow(47, "@"),
    Throw(48, "@ flags:b expression:x"),
    ListLiteral(49, "@ type:x expressions:*x"),
    MapLiteral(50, "@ keyType:x valueType:x entries:*MapEntry"),
    AwaitExpression(51, "@ operand:x check:?x"),
    FunctionExpression(52, "@ id:u function:x"),
    Let(53, "@ variable:x body:x"),
    Instantiation(54, "@ expression:x types:*x"),
    PositiveIntLiteral(55, "@ value:u"),
    NegativeIntLiteral(56, "@ value:u"),
    BigIntLiteral(57, "@ value:s"),
    ConstListLiteral(58, "@ type:x expressions:*x"),
    ConstMapLiteral(59, "@ keyType:x valueType:x entries:*MapEntry"),
    ConstructorTearOff(60, "@ target:r"),
    ExpressionStatement(61, "expression:x"),
    Block(62, "@ end:o contexts:u statements:*x scope:?*Context"),
    EmptyStatement(63),
    AssertStatement(64, "condition:x start:o end:o message:?x"),
    LabeledStatement(65, "@ body:x"),
    BreakStatement(66, "@ label:l"),
    WhileStatement(67, "@ contexts:u condition:x body:x scope:?*Context"),
    DoStatement(68, "@ body:x condition:x"),
    ForStatement(69, "@ contexts:u variables:*x condition:?x updates:*x body:x scope:?*Context"),
    ForInStatement(70, "@ bodyOffset:o contexts:u variable:x iterable:x body:x scope:?*Context"),
    SwitchStatement(71, "@ exhaustive:b expression:x type:?x cases:*SwitchCase"),
    ContinueSwitchStatement(72, "@ index:u"),
    IfStatement(73, "@ condition:x then:x otherwise:x"),
    ReturnStatement(74, "@ expression:?x"),
    TryCatch(75, "@ body:x flags:b catches:*Catch"),
    TryFinally(76, "@ body:x finalizer:x"),
    YieldStatement(77, "@ flags:b expression:x"),
    VariableStatement(78, "@ declaration:x"),
    FunctionDeclaration(79, "@ variable:x id:u function:x"),
    AsyncForInStatement(80, "@ bodyOffset:o contexts:u variable:x iterable:x body:x scope:?*Context"),
    AssertBlock(81, "statements:*x"),
    BlockExpression(82, "@ contexts:u statements:*x value:x scope:?*Context"),
    TypedefTearOff(83, "@ parameters:*TypeParameter expression:x types:*x"),
    RedirectingFactoryTearOff(84, "@ target:r"),
    ExtensionTypeDeclaration(
        85,
        "ref:r name:s annotations:*x uri:p @ flags:b parameters:*TypeParameter representation:x representationName:s interfaces:*x procedures:*x descriptors:*Descriptor"),
    TypedefType(87, "nullability:b ref:z types:*x"),
    InstanceGetterInvocation(89, "access:b flags:b @ receiver:x name:n args:Arguments functionType:x target:r origin:z"),
    InvalidType(90),
    DynamicType(91),
    VoidType(92),
    InterfaceType(93, "nullability:b ref:r types:*x"),
    FunctionType(94, "nullability:b parameters:*TypeParameter required:u count:u positional:*x named:*NamedType result:x"),
    TypeParameterType(95, "nullability:b index:u"),
    SimpleInterfaceType(96, "nullability:b ref:r"),
    SimpleFunctionType(97, "nullability:b positional:*x result:x"),
    NeverType(98, "nullability:b"),
    IntersectionType(99, "left:x right:x"),
    RecordType(100, "nullability:b positional:*x named:*NamedType"),
    RecordIndexGet(101, "@ receiver:x type:x index:u"),
    RecordNameGet(102, "@ receiver:x type:x name:s"),
    ExtensionType(103, "nullability:b ref:r types:*x erasure:x"),
    RecordLiteral(104, "@ positional:*x named:*NamedExpression type:x"),
    ConstRecordLiteral(105, "@ positional:*x named:*NamedExpression type:x"),
    ConstantExpression(106, "@ type:x constant:c"),
    FutureOrType(107, "nullability:b type:x"),
    FileUriConstantExpression(108, "@ uri:p type:x constant:c"),
    SetLiteral(109, "@ type:x expressions:*x"),
    ConstSetLiteral(110, "@ type:x expressions:*x"),
    ListConcatenation(111, "@ type:x expressions:*x"),
    SetConcatenation(112, "@ type:x expressions:*x"),
    MapConcatenation(113, "@ keyType:x valueType:x expressions:*x"),
    InstanceCreation(114, "@ ref:r types:*x fields:*FieldValue asserts:*x unused:*x"),
    Extension(115, "ref:r name:s annotations:*x uri:p @ flags:b parameters:*TypeParameter on:x descriptors:*Descriptor"),
    FileUriExpression(116, "uri:p @ expression:x"),
    NullCheck(117, "@ operand:x"),
    InstanceGet(118, "access:b @ receiver:x name:n type:x target:r origin:z"),
    InstanceSet(119, "access:b @ receiver:x name:n value:x target:r origin:z"),
    InstanceInvocation(120, "access:b flags:b @ receiver:x name:n args:Arguments functionType:x type:x target:r origin:z"),
    InstanceTearOff(121, "access:b @ receiver:x name:n type:x target:r origin:z"),
    DynamicGet(122, "access:b @ receiver:x name:n"),
    DynamicSet(123, "access:b @ receiver:x name:n value:x"),
    DynamicInvocation(124, "access:b flags:b @ receiver:x name:n args:Arguments"),
    FunctionInvocation(125, "access:b @ receiver:x args:Arguments functionType:x"),
    FunctionTearOff(126, "@ receiver:x"),
    LocalFunctionInvocation(127, "@ variable:v args:Arguments functionType:x"),
    AndPattern(128, "@ left:x right:x"),
    AssignedVariablePattern(129, "@ name:s type:x variable:v matched:?x flags:b"),
    CastPattern(130, "@ pattern:x type:x"),
    ConstantPattern(131, "@ expression:x type:?x equals:z equalsType:?x"),
    InvalidPattern(132, "@ invalid:x variables:*x"),
    ListPattern(
        133,
        "@ type:?x patterns:*x requiredType:x matched:x flags:b lookup:x length:r lengthType:x check:r checkType:x sublist:r sublistType:x minus:r minusType:x indexGet:r indexGetType:x"),
    MapPattern(
        134,
        "@ keyType:?x valueType:?x entries:*x requiredType:x matched:x flags:b lookup:x contains:r containsType:x indexGet:r indexGetType:x"),
    NamedPattern(135, "@ name:s pattern:x field:n access:b target:z result:?x record:?x index:u types:?*x"),
    NullAssertPattern(136, "@ pattern:x"),
    NullCheckPattern(137, "@ pattern:x"),
    ObjectPattern(138, "@ requiredType:x fields:*x matched:x check:b"),
    OrPattern(139, "@ left:x right:x variables:*v"),
    RecordPattern(140, "@ patterns:*x requiredType:x matched:x check:b lookup:x"),
    RelationalPattern(141, "@ kind:b expression:x type:?x matched:?x access:b name:?n target:z types:?*x functionType:?x"),
    RestPattern(142, "@ pattern:?x"),
    VariablePattern(143, "@ type:?x variable:x matched:x"),
    WildcardPattern(144, "@ type:?x"),
    MapPatternEntry(145, "@ key:x value:x keyType:?x"),
    MapPatternRestEntry(146, "@"),
    PatternSwitchStatement(147, "@ expression:x type:?x cases:*PatternCase"),
    SwitchExpression(148, "@ expression:x type:?x cases:*SwitchExpressionCase result:?x"),
    IfCaseStatement(149, "@ expression:x guard:Guard then:x otherwise:?x matched:?x"),
    PatternAssignment(150, "@ pattern:x expression:x matched:?x"),
    PatternVariableDeclaration(151, "@ pattern:x initializer:x flags:b matched:?x"),
    NullType(152),
    RedirectingFactoryInvocation(153, "@ target:r expression:x"),
    VariableDeclaration(154, "@ captures:?*u variable:x"),
    LocalVariable(155, "@ equals:o annotations:*x flags:u name:s type:x initializer:?x"),
    LateVariable(156, "@ equals:o annotations:*x flags:u name:s type:x initializer:?x"),
    SyntheticVariable(157, "@ equals:o annotations:*x flags:u name:s type:x initializer:?x"),
    CatchVariable(158, "@ equals:o annotations:*x flags:u name:s type:x initializer:?x"),
    PositionalParameter(159, "@ equals:o annotations:*x flags:u name:s type:x initializer:?x"),
    NamedParameter(160, "@ equals:o annotations:*x flags:u name:s type:x initializer:?x"),
    ThisVariable(161, "@ equals:o annotations:*x flags:u name:s type:x initializer:?x"),
    LocalFunctionVariable(162, "@ equals:o annotations:*x flags:u name:s type:x initializer:?x"),
    ConstVariable(163, "@ equals:o annotations:*x flags:u name:s type:x initializer:?x"),
    NullConstant(256),
    BoolConstant(257, "value:b"),
    IntConstant(258, "value:x"),
    DoubleConstant(259, "value:f"),
    StringConstant(260, "value:s"),
    SymbolConstant(261, "library:z name:s"),
    MapConstant(262, "keyType:x valueType:x entries:*MapPair"),
    ListConstant(263, "type:x entries:*c"),
    InstanceConstant(264, "ref:r types:*x fields:*ConstField"),
    InstantiationConstant(265, "target:c types:*x"),
    StaticTearOffConstant(266, "target:r"),
    TypeLiteralConstant(267, "type:x"),
    UnevaluatedConstant(268, "expression:x"),
    SetConstant(269, "type:x entries:*c"),
    TypedefTearOffConstant(270, "parameters:*TypeParameter target:c types:*x"),
    ConstructorTearOffConstant(271, "target:r"),
    RedirectingFactoryTearOffConstant(272, "target:r"),
    RecordConstant(273, "positional:*c named:*NamedConstant type:x"),
    ConstField(-1, "field:r value:c"),
    NamedConstant(-1, "name:s value:c"),
    MapPair(-1, "key:c value:c");

    val fields =
        shape
            .split(' ')
            .filter { it.isNotEmpty() }
            .mapIndexed { i, s ->
                val token = if (s == "@") "at:o" else s
                WireField(i, token.substringBefore(':'), token.substringAfter(':'))
            }
    internal val indexes = fields.associate { it.name to it.index }
    val variable
        get() = tag in 155..163

    val constant
        get() = tag >= 256

    internal val scope
        get() =
            when (this) {
                FunctionNode,
                Block,
                BlockExpression,
                AssertBlock,
                Let,
                ForStatement,
                ForInStatement,
                AsyncForInStatement,
                Catch,
                Typedef -> true
                else -> false
            }

    companion object {
        const val VERSION = 141
        const val MAGIC = 0x90abcdef.toInt()
        private val tags = entries.filter { it.tag >= 0 }.associateBy { it.tag }

        fun byTag(tag: Int) = tags[tag] ?: error("Unknown Kernel tag $tag")
    }
}

class WireField internal constructor(val index: Int, val name: String, spec: String) {
    val optional = spec.startsWith("?")
    val list = spec.contains('*')
    val type = spec.trimStart('?', '*')
    val embedded: Kind? by lazy { if (type.length > 1) Kind.valueOf(type) else null }
}
