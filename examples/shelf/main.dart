import 'catalog.dart';
import 'kotlin.g.dart' as kt;

void main() {
  final book = lookup(7)!;
  final before = kt.summary(7);
  final returned = kt.advance(book, 2);
  final after = kt.summary(7);
  final next = kt.preview(book);
  final doubled = kt.measure(book, (value) => value * 2);
  if (!identical(book, returned) ||
      book.read != 42 ||
      next != 43 ||
      doubled != 84 ||
      before != '海风来信 · 还在读' ||
      after != '海风来信 · 已读 42 页' ||
      kt.maybeTitle(7) != book.title ||
      kt.maybeTitle(-1) != null ||
      kt.summary(-1) != '未找到') {
    throw StateError('Interop mismatch: $before / $after / ${book.read}');
  }
  final position = kt.position(book);
  kt.writePosition(position, 44);
  if (position.get() != 44 ||
      book.read != 44 ||
      kt.bookTitle(book).get() != book.title) {
    throw StateError('Bound reference did not resolve the original book');
  }
  position.set(42);
  print(before);
  print(after);
  print('same object: ${identical(book, returned)}');
  print('callbacks: $next / $doubled');
  print('missing: ${kt.summary(-1)}');
}
