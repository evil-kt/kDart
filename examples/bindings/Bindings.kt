package bindings

import dart.kflutter.*
import kflutter.*
import kflutter.MediaQuery
import kflutter.Theme
import kflutter.View
import kotlin.reflect.KMutableProperty0
import kotlin.reflect.KProperty0

private val ProfileName = environmentKey<String>()
private val ProfileKind = environmentKey("Reader")

private class Summary(val active: KProperty0<Boolean>) : View() {
    private val reminders by active
    private val name by environment(ProfileName)
    private val kind by environment(ProfileKind)
    private val theme by environment(Theme)
    private val locale by environment(CurrentLocale)
    private val media by environment(MediaQuery)
    private val title get() = if (name == "") "Guest" else name

    override fun body() = ui {
        VStack(alignment = CrossAxisAlignment.start, spacing = 6) {
            Text("$kind  /  ${locale.languageCode}").fontSize(13).foregroundColor(theme.colorScheme.primary)
            Text(title, style = theme.textTheme.titleLarge).bold()
            Text(if (reminders) "Daily reminder on" else "Daily reminder off").fontSize(14)
        }.padding(if (media.size.width < 380.0) 14 else 20)
            .decoration(BoxDecoration(color = Color(0xFFE0F2EBL), borderRadius = BorderRadius.circular(20.0)))
    }
}

private class Editor(val source: KMutableProperty0<String>, val enabled: KMutableProperty0<Boolean>) : View() {
    // Reads and writes follow the current parent even when Flutter reuses this State.
    private var name by source
    private var clears by state(0)
    override fun body() = ui {
        VStack(alignment = CrossAxisAlignment.stretch, spacing = 12) {
            TextField("Display name", ::name)
            Toggle("Daily reminder", enabled)
            Button("Clear name ($clears)") {
                name = ""
                clears++
            }
        }
    }
}

class Profiles : View() {
    private var first by state("Ada")
    private var second by state("Lin")
    private var alternate by state(false)
    private var reminders by state(true)
    private var history by state(emptyList<String>())
    private val saved get() = if (history.size == 0) null else history[history.size - 1]
    private val name get() = if (alternate) second else first

    override fun body() = ui {
        ScrollView {
            VStack(alignment = CrossAxisAlignment.stretch, spacing = 18) {
                HStack {
                    Icon(Icons.auto_stories_rounded)
                    SizedBox(width = 10.0)
                    Text("Reading profiles").fontSize(22).bold().expanded()
                }
                Summary(::reminders)
                    .environment(ProfileName, name)
                    .environment(ProfileKind, if (alternate) "Second" else "First")
                Editor(if (alternate) ::second else ::first, ::reminders)
                HStack(spacing = 10) {
                    Button("Switch profile") { alternate = !alternate }.expanded()
                    Button("Save") { history = history + name }.expanded()
                }
                HStack {
                    Text(saved ?: "No saved name").fontSize(14).expanded()
                    Text("Saves: ${history.size}").fontSize(14)
                }
            }.padding(24)
        }
    }
}

fun App(): Widget = MaterialApp(
    debugShowCheckedModeBanner = false,
    theme = ThemeData(colorSchemeSeed = Color(0xFF156953L)),
    home = Scaffold(body = SafeArea(child = Center(child = Container(
        constraints = BoxConstraints(maxWidth = 460.0),
        child = Profiles()
    ))))
)
