import dart.pages.advance
import dart.pages.pageLabel

fun main() {
    val next = advance(4L) { current -> current + 2L }
    println(pageLabel(next, "卡片"))
}
