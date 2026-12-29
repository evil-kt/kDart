import dart.math.Point
import dart.math.max
import dart.math.pi
import dart.math.sqrt

fun main() {
    val origin = Point(0L, 0L)
    val end = Point(3L, 4L)
    val distance = origin.distanceTo(end)
    val longest = max(end.x, end.y)
    println("distance=${distance.toInt()}, longest=$longest, sqrt=${sqrt(81L).toInt()}, pi=${pi > 3.0}")
}
