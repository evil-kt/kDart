package demo

import kotlin.reflect.KMutableProperty0
import dart.catalog.Book
import dart.catalog.lookup as findBook
import dart.catalog.caption
import dart.catalog.withPages

fun progress(pages: Long) = if (pages >= 42L) "已读 $pages 页" else "还在读"

fun advance(book: Book, amount: Long): Book {
    book.read = book.read + amount
    return book
}

fun summary(id: Long): String {
    val book = findBook(id) ?: return "未找到"
    return caption(book)
}

fun maybeTitle(id: Long) = findBook(id)?.title

fun preview(book: Book) = withPages(book) { pages -> pages + 1L }

fun measure(book: Book, transform: (Long) -> Long) = transform(book.read)

// A bound Dart field stays live when passed through Kotlin. A final field exposes reads only.
fun position(book: Book) = book::read
fun bookTitle(book: Book) = book::title
fun writePosition(target: KMutableProperty0<Long>, pages: Long) = target.set(pages)
