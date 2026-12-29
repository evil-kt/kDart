package signals

import dart.kflutter.*
import dart.meters.*
import kflutter.*
import kflutter.Observable
import kflutter.View

class ReadingLog(val initial: Long) : Observable() {
    var pages by observable(initial)
    val session get() = if (pages == 0L) "Ready to start" else "Reading now"
    val minutes by computed { pages * 2L }

    fun advance() {
        pages = pages + 10L
    }
}

class ReadingTime(val input: ReadingLog) : View() {
    private val book by observed(input)
    private val label by computed { "${book.minutes} minutes of reading" }

    override fun body() = ui {
        watch({ book.minutes }, immediate = true) { next, old ->
            record("minutes:$old:$next")
        }
        effect {
            val current = label
            record("show:$current")
            onDispose { record("hide:$current") }
        }
        Text(label).fontSize(14)
    }
}

class LastEdit(val input: ReadingLog) : View() {
    private var lastChange by state("Read a few pages to begin")

    init {
        watch(input::pages) { value, old ->
            lastChange = "$old to $value pages"
            record("pages:$old:$value")
        }
    }

    override fun body() = ui { Text(lastChange).fontSize(14) }
}

class Dashboard : View() {
    private val book by observed { ReadingLog(30L) }
    private var alternate by state(false)
    private val goal by observed(targetFor(alternate))
    private val activity by observed(goalStats())
    private val remaining by computed {
        val gap = goal - book.pages
        if (gap > 0L) gap else 0L
    }
    private val status by computed { if (remaining == 0L) "Goal reached" else "$remaining pages left" }

    init {
        effect(::goal) {
            val current = goal
            record("start:$current")
            onDispose { record("stop:$current") }
        }
    }

    override fun body() = ui {
        VStack(spacing = 17, alignment = CrossAxisAlignment.stretch) {
            HStack(spacing = 10) {
                Icon(Icons.auto_stories_rounded)
                Text("Reading log").fontSize(23).bold().expanded()
            }
            VStack(spacing = 10, alignment = CrossAxisAlignment.start) {
                Text(book.session).fontSize(14)
                HStack {
                    Text("${book.pages}").fontSize(40).bold()
                    Text(" / $goal pages").fontSize(17)
                }
                Text(status).fontSize(17).bold()
                ReadingTime(book)
            }.padding(22).decoration(BoxDecoration(color = Color(0xFFDDEFE6L), borderRadius = BorderRadius.circular(20.0)))
            HStack(spacing = 12) {
                Button("Read 10 pages") { book.advance() }.id("read").expanded()
                Button("Reset") { book.pages = 0L }.id("reset").expanded()
            }
            Toggle("Weekend goal", ::alternate)
            Button("Adjust goal") { raiseTarget(alternate) }.id("goal")
            HStack {
                LastEdit(book).expanded()
                Text("Edits: ${activity.adjustments}").fontSize(13)
            }
        }.padding(24)
    }
}

fun App(): Widget = MaterialApp(
    title = "Reading log",
    debugShowCheckedModeBanner = false,
    theme = ThemeData(colorSchemeSeed = Color(0xFF156953L)),
    home = Scaffold(body = SafeArea(child = Center(child = Container(
        constraints = BoxConstraints(maxWidth = 460.0),
        child = ui { ScrollView { Dashboard() } }
    ))))
)
