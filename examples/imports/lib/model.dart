class Item<T> {
  final T value;
  Item(this.value);
  T read({required bool enabled, T? fallback}) =>
      enabled ? value : fallback ?? value;
}

T first<T>(List<T> items) => items.first;
