import 'kotlin.g.dart' as kt;

// 📚 书籍编号由 Dart 侧定义。
typedef BookId = int;

class Book {
  final String title;
  int read;
  Book(this.title, this.read);
}

final _book = Book('海风来信', 40);

Book? lookup(BookId id) => id == 7 ? _book : null;

int withPages(Book book, int Function(int) transform) => transform(book.read);

// Kotlin calls this function. Its Dart body calls back into another Kotlin declaration.
String caption(Book book) => '${book.title} · ${kt.progress(book.read)}';
