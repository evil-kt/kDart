import local.catalog.lookup as findBook
import local.catalog.title
import dart.math.max
import pub.characters.Characters

fun main() {
    val book = findBook(7) ?: return
    val text: String = book.read()
    val count = max(Characters(text).length, 1)
    println(title(book))
    println(title(book, prefix = null))
    println(count)
}
