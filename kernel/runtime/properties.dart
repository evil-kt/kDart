// Bound references need a shared type identity on both sides of a Dart import.
class KProperty0<T> {
  final T Function() _read;
  const KProperty0(this._read);
  T get() => _read();
}

class KMutableProperty0<T> extends KProperty0<T> {
  final void Function(T) _write;
  const KMutableProperty0(T Function() read, this._write) : super(read);
  void set(T value) => _write(value);
}

/// A lazily initialized Kotlin property. The read is retried if it throws.
class KLazy<T> {
  final T Function() _read;
  late final T value = _read();
  KLazy(this._read);
}
