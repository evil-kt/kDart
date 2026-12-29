package kflutter

import dart.kflutter.*
import kotlin.reflect.KProperty
import kotlin.reflect.KProperty0
import kotlin.reflect.KMutableProperty0

// Compile-time API. FIR binds these declarations before the kFlutter lowering runs.
@DslMarker
annotation class UiDsl

/** Compatibility surface only. The argument is already a complete UI node. */
@Target(AnnotationTarget.FUNCTION)
annotation class UiIdentity

// The small convenience vocabulary is declared here. Native widgets obtain
// their content shape directly from the resolved Dart constructor.
@Target(AnnotationTarget.FUNCTION)
annotation class UiLayout(val target: String, val size: String = "", val outer: String = "")

@Target(AnnotationTarget.VALUE_PARAMETER)
annotation class UiParam(val name: String)

interface Element
interface Label : Element
interface ButtonElement : Element

// Placement consumes the child. A render-object wrapper outside it would
// separate Flutter's ParentDataWidget from its Flex/Stack parent.
interface Placed<out T : Element>

@UiDsl
interface UiScope {
    @UiLayout("Column", "MainAxisSize.min")
    fun VStack(spacing: Int = 0, @UiParam("crossAxisAlignment") alignment: CrossAxisAlignment = TODO(), content: FlexScope.() -> Unit): Element
    @UiLayout("Row")
    fun HStack(spacing: Int = 0, @UiParam("crossAxisAlignment") alignment: CrossAxisAlignment = TODO(), mainAxisSize: MainAxisSize = TODO(),
               content: FlexScope.() -> Unit): Element
    @UiLayout("Stack")
    fun ZStack(alignment: AlignmentGeometry = TODO(), content: StackScope.() -> Unit): Element
    @UiLayout("Column", "MainAxisSize.min", "SingleChildScrollView")
    fun ScrollView(spacing: Int = 0, content: UiScope.() -> Unit): Element
    fun LazyColumn(count: Int, spacing: Int = 0, shrinkWrap: Boolean = false, content: UiScope.(Int) -> Unit): Element
    fun LazyGrid(count: Int, columns: Int, extent: Double, spacing: Int = 0, shrinkWrap: Boolean = false, content: UiScope.(Int) -> Unit): Element
    fun Dynamic(content: UiScope.() -> Unit): Element
    fun Themed(content: UiScope.(ThemeData) -> Unit): Element
    fun Text(value: String, style: TextStyle? = null): Label
    fun Text(content: () -> String): Label
    fun Icon(symbol: IconData, size: Int = 24, color: Color? = null): Element
    fun Button(label: String, action: (() -> Unit)?): ButtonElement
    fun Button(action: (() -> Unit)?, content: UiScope.() -> Unit): ButtonElement
    fun Toggle(label: String, value: KMutableProperty0<Boolean>): Element
    fun TextField(label: String, value: KMutableProperty0<String>): Element
    @Deprecated("Use the Widget expression directly", ReplaceWith("widget"))
    @UiIdentity
    fun node(widget: Widget): Element
}

@UiDsl
interface FlexScope : UiScope {
    fun Spacer(flex: Int = 1): Placed<Element>
    fun <T : Element> T.expanded(flex: Int = 1): Placed<T>
    fun <T : Element> T.flexible(flex: Int = 1, fit: FlexFit = TODO()): Placed<T>
}

@UiDsl
interface StackScope : UiScope {
    fun <T : Element> T.positioned(
        left: Int = TODO(), top: Int = TODO(), right: Int = TODO(), bottom: Int = TODO(),
        width: Int = TODO(), height: Int = TODO()
    ): Placed<T>
    fun <T : Element> T.positionedFill(): Placed<T>
}

// Keep a star import of the raw Flutter factory from masking a missing FlexScope.
@Deprecated("Spacer requires HStack or VStack", level = DeprecationLevel.ERROR)
external fun UiScope.Spacer(flex: Int = 1): Nothing

external fun ui(content: UiScope.() -> Unit): Widget

// The receiver type survives general modifiers, including through a type-specific modifier.
external fun <Self : Element> Self.id(key: String): Self
external fun <Self : Element> Self.padding(all: Int): Self
external fun <Self : Element> Self.padding(horizontal: Int, vertical: Int): Self
external fun <Self : Element> Self.background(color: Color): Self
external fun <Self : Element> Self.cornerRadius(radius: Int): Self
external fun <Self : Element> Self.frame(width: Int = TODO(), height: Int = TODO()): Self
external fun <Self : Element> Self.centered(): Self
external fun <Self : Element> Self.onTap(action: () -> Unit): Self
external fun <T : Element> T.decoration(decoration: Decoration): T
external fun <T : Element> T.theme(data: ThemeData): T
external fun <T : Element> T.defaultTextStyle(style: TextStyle): T
external fun <T : Element> T.iconTheme(data: IconThemeData): T
external fun <T : Element> T.filledButtonTheme(style: ButtonStyle): T
external fun <T : Element> Placed<T>.id(key: String): Placed<T>

external fun <T : Element> T.fillWidth(): T
external fun <T : Element> T.fillHeight(): T
external fun <T : Element> T.opacity(value: Double): T
external fun Label.singleLine(): Label
external fun Label.maxLines(lines: Int): Label
external fun Label.textStyle(style: TextStyle?): Label
external fun Label.fontSize(size: Int): Label
external fun Label.bold(): Label
external fun Label.fontWeight(weight: FontWeight): Label
external fun Label.fontFamily(name: String): Label
external fun Label.lineHeight(factor: Double): Label
external fun Label.foregroundColor(color: Color): Label
external fun Label.foregroundColor(read: () -> Color): Label
external fun ButtonElement.buttonStyle(style: ButtonStyle): ButtonElement
external fun Placed<ButtonElement>.buttonStyle(style: ButtonStyle): Placed<ButtonElement>

class EnvironmentKey<T> private constructor()
external fun <T> environmentKey(): EnvironmentKey<T>
external fun <T> environmentKey(default: T): EnvironmentKey<T>
external fun <T : Element, V> T.environment(key: EnvironmentKey<V>, value: V): T

object Theme
object CurrentLocale
object MediaQuery

interface EnvironmentValue<T> {
    operator fun getValue(view: View, property: KProperty<*>): T
}

// Native interfaces, also used by Dart Analyzer projections of user libraries.
interface Listenable
interface ValueListenable<out T> : Listenable { val value: T }
interface ChangeNotifier : Listenable
interface ValueNotifier<T> : ValueListenable<T>, ChangeNotifier { override var value: T }

interface SignalOwner {
    fun observable(initial: Long): ObservableValue<Long> = TODO()
    fun <T> observable(initial: T): ObservableValue<T> = TODO()
    fun <T> computed(read: () -> T): ComputedValue<T> = TODO()
}

abstract class Observable : ChangeNotifier, SignalOwner

interface ObservableValue<T> {
    operator fun getValue(owner: SignalOwner, property: KProperty<*>): T
    operator fun setValue(owner: SignalOwner, property: KProperty<*>, value: T)
}

interface ComputedValue<T> {
    operator fun getValue(owner: SignalOwner, property: KProperty<*>): T
}

interface ObservedValue<T> {
    operator fun getValue(view: View, property: KProperty<*>): T
}

interface EffectScope {
    fun onDispose(cleanup: () -> Unit)
}

abstract class View : Widget, Element, SignalOwner {
    fun <T> observed(source: ValueListenable<T>): ObservedValue<T> = TODO()
    fun <M : Listenable> observed(source: M): ObservedValue<M> = TODO()
    fun <M : ChangeNotifier> observed(create: () -> M): ObservedValue<M> = TODO()
    fun <T> watch(source: KProperty0<T>, immediate: Boolean = false, change: (T, T) -> Unit): Unit = TODO()
    fun <T> watch(source: () -> T, immediate: Boolean = false, change: (T, T) -> Unit): Unit = TODO()
    fun effect(body: EffectScope.() -> Unit): Unit = TODO()
    fun <T> effect(key: T, body: EffectScope.() -> Unit): Unit = TODO()
    fun <T> effect(key: KProperty0<T>, body: EffectScope.() -> Unit): Unit = TODO()
    abstract fun body(): Widget
    fun state(initial: Long): StateValue<Long> = TODO()
    fun <T> state(initial: T): StateValue<T> = TODO()
    fun <T> environment(key: EnvironmentKey<T>): EnvironmentValue<T> = TODO()
    fun environment(key: Theme): EnvironmentValue<ThemeData> = TODO()
    fun environment(key: CurrentLocale): EnvironmentValue<Locale> = TODO()
    fun environment(key: MediaQuery): EnvironmentValue<MediaQueryData> = TODO()
}

interface StateValue<T> {
    operator fun getValue(view: View, property: KProperty<*>): T
    operator fun setValue(view: View, property: KProperty<*>, value: T)
}
