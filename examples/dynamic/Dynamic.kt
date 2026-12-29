package demo

import dart.kflutter.*
import dart.trace.*
import kflutter.*
import kflutter.Element
import kflutter.Observable
import kflutter.View

class Counters : Observable() {
    var mint by observable(2L)
    var iris by observable(5L)
}

private fun <T : Element> T.panel(fill: Color): T =
    padding(19).decoration(BoxDecoration(color = fill, borderRadius = BorderRadius.circular(21.0)))

private fun UiScope.badge(name: String) {
    Text(stamp(name)).fontSize(11).fontWeight(FontWeight.w600).foregroundColor(Color(0xFF536560L))
}

class Board(val input: Counters) : View() {
    private val counts by observed(input)
    private var followIris by state(false)
    private val reached by computed { counts.mint >= 5L }

    init {
        watch(input::mint) { next, old -> record("mint $old to $next") }
        effect(::followIris) {
            val target = if (followIris) "iris" else "mint"
            record("follow $target")
            onDispose { record("leave $target") }
        }
    }

    override fun body() = ui {
        VStack(spacing = 18, alignment = CrossAxisAlignment.stretch) {
            val status = if (reached) "Mint reached 5" else "Mint below 5"
            HStack {
                Text("Local updates").fontSize(25).bold().expanded()
                badge("page")
            }
            Text("Each counter tracks one Kotlin expression.")
                .fontSize(14).foregroundColor(Color(0xFF50655FL))
            HStack(spacing = 14) {
                VStack(spacing = 9, alignment = CrossAxisAlignment.stretch) {
                    Text("Mint").fontSize(16).bold().foregroundColor(Color(0xFF12634EL))
                    Text("${counts.mint}").fontSize(37).bold()
                    Text(valueStamp("mint", counts.mint)).fontSize(11).fontWeight(FontWeight.w600).foregroundColor(Color(0xFF536560L))
                    Button("Add 1") { counts.mint++ }.id("mintPlus")
                }.panel(Color(0xFFDDF3EAL)).id("mint").expanded()
                VStack(spacing = 9, alignment = CrossAxisAlignment.stretch) {
                    Text("Iris").fontSize(16).bold().foregroundColor(Color(0xFF594494L))
                    Text("${counts.iris}").fontSize(37).bold()
                    Text(valueStamp("iris", counts.iris)).fontSize(11).fontWeight(FontWeight.w600).foregroundColor(Color(0xFF536560L))
                    Button("Add 1") { counts.iris++ }
                        .buttonStyle(FilledButton.styleFrom(backgroundColor = Color(0xFF6250A2L))).id("irisPlus")
                }.panel(Color(0xFFEEEAFBL)).id("iris").expanded()
            }
            VStack(spacing = 8, alignment = CrossAxisAlignment.stretch) {
                HStack {
                    if (followIris) {
                        Text("Iris  /  ${counts.iris}").bold().fontSize(19)
                    } else {
                        Text("Mint  /  ${counts.mint}").bold().fontSize(19)
                    }
                    Spacer()
                    Text(valueStamp("linked", if (followIris) counts.iris else counts.mint)).fontSize(11).fontWeight(FontWeight.w600).foregroundColor(Color(0xFF536560L))
                }
                Toggle("Follow Iris", ::followIris)
            }.panel(Color(0xFFEAF0EEL))
            Text("$status     /     ${stamp("threshold")}")
                .foregroundColor(if (reached) Color(0xFF11624CL) else Color(0xFF835D26L))
                .fontWeight(FontWeight.w600).fontSize(14)
            Button("Reset both") {
                counts.mint = 2L
                counts.iris = 5L
            }.id("reset")
        }.padding(24)
    }
}

private class Demo : View() {
    private val counters by observed { Counters() }

    override fun body() = MaterialApp(
        title = "Local updates",
        debugShowCheckedModeBanner = false,
        theme = ThemeData(colorSchemeSeed = Color(0xFF156953L), scaffoldBackgroundColor = Color(0xFFF6F8F6L)),
        home = Scaffold(body = SafeArea(child = Center(child = Container(
            constraints = BoxConstraints(maxWidth = 460.0),
            child = ui { ScrollView { Board(counters) } }
        ))))
    )
}

fun App(): Widget = Demo()
