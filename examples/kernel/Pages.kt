package pages

fun pageLabel(page: Int, title: String?): String {
    val name = title?.trim() ?: return "未命名"
    val section = when {
        page < 1 -> "封面"
        page <= 5 -> "试读"
        else -> "正文"
    }
    return "$name · $section · 第 $page 页"
}

fun advance(current: Int, transform: (Int) -> Int): Int = transform(current)
fun turns(steps: Int) = steps / 2

fun total(limit: Int): Int {
    var count = 0
    var current = 1
    while (current <= limit) {
        count += current
        current++
    }
    return count
}
