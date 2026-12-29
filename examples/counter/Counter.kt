package counter

import dart.kflutter.*
import kflutter.*
import kflutter.View

private class ResetButton(val reset: () -> Unit) : View() {
    override fun body() = ui {
        Button("Reset") { reset() }.buttonStyle(FilledButton.styleFrom(backgroundColor = Color(0xFF4D5260L)))
    }
}

private fun counterButtons() = buttonBackground(
    FilledButton.styleFrom(backgroundColor = Color(0xFF176F61L), foregroundColor = Color(0xFFFFFFFFL),
        disabledBackgroundColor = Color(0xFF888888L))
) { pressed, hovered, focused, disabled ->
    if (disabled) null else if (pressed) Color(0xFF003830L)
    else if (hovered) Color(0xFF09584CL) else if (focused) Color(0xFF196755L) else null
}

class Counter : View() {
    private var count by state(0)

    override fun body() = ui {
        Themed { theme ->
            VStack(spacing = 16) {
                HStack(mainAxisSize = MainAxisSize.min) {
                    Text("Counter", style = theme.textTheme.titleLarge)
                        .foregroundColor(theme.colorScheme.primary)
                        .padding(8).fontSize(26).bold().flexible(fit = FlexFit.loose)
                }
                Button("Count: $count") { count++ }.id("add")
                if (count > 0L) {
                    ResetButton { count = 0 }.id("reset")
                }
            }.filledButtonTheme(counterButtons()).padding(24).centered()
        }
    }
}

fun App(): Widget = MaterialApp(
    debugShowCheckedModeBanner = false,
    theme = ThemeData(colorScheme = ColorScheme.fromSeed(seedColor = Color(0xFF3E4095L), primary = Color(0xFF3E4095L))),
    home = Scaffold(body = ui {
        Counter().theme(ThemeData(
            colorScheme = ColorScheme.fromSeed(seedColor = Color(0xFF176F61L), primary = Color(0xFF176F61L)),
            textTheme = TextTheme(titleLarge = TextStyle(letterSpacing = 1.5, fontSize = 19.0))
        ))
    })
)
