class Box<T> {
  final T value;
  Box(this.value);
  T read() => value;
}

class Book extends Box<String> {
  Book(super.value);
}

Book? lookup(int id) => id == 7 ? Book('湖心邮局') : null;
String title(Book book, {String? prefix = '试读'}) =>
    '${prefix ?? "空"} ${book.value}';
