package pages

fun main() {
    val first = 2
    val page = advance(first) { previous -> previous + total(4) }
    println(pageLabel(page, "  海风来信  "))
    println("翻页 ${turns(page + 1)} 次")
    println(pageLabel(0, null))
}
