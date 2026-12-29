package kdart

/** Declarations in an API header are resolved by K2. Only Dart names can cross the boundary. */
@Target(AnnotationTarget.FILE) annotation class DartApi(val uri: String, val web: String = "")

@Target(AnnotationTarget.CLASS, AnnotationTarget.PROPERTY, AnnotationTarget.FUNCTION, AnnotationTarget.VALUE_PARAMETER)
annotation class DartName(val name: String)

@Target(AnnotationTarget.CLASS, AnnotationTarget.VALUE_PARAMETER, AnnotationTarget.FUNCTION) annotation class DartNamed

@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION) annotation class DartConst

@Target(AnnotationTarget.CLASS) annotation class DartMixin

@Target(AnnotationTarget.FUNCTION) annotation class DartFactory

/** await and chain are Kotlin lowering operations. Native members come from dart:async. */
class Future<out T> private constructor() {
    suspend fun await(): T = TODO()
    fun <R> chain(onValue: (T) -> Future<R>): Future<R> = TODO()
    // DART_ASYNC_MEMBERS
}

external fun <T> future(block: suspend () -> T): Future<T>

external fun launch(block: suspend () -> Unit)

external fun <T> completed(value: T): Future<T>

external fun completedVoid(): Future<Unit>

external fun <T> identical(a: T, b: T): Boolean

external fun rethrowError(): Nothing

/** Bind an external function to a JavaScript member in a browser-only library. */
@Target(AnnotationTarget.FUNCTION) annotation class DartJS(val member: String)

/** Compiler-owned alternate call shape. Never emitted as a Dart declaration. */
@Target(AnnotationTarget.FUNCTION) annotation class DartContent(val key: String)
