package reader

import dart.kflutter.*
import dart.kflutter.Icon as FlutterIcon
import dart.cover.seascape
import kflutter.*
import kflutter.Element
import kflutter.Theme
import kflutter.View
import kotlin.reflect.KMutableProperty0

private fun paper(night: Boolean) = if (night) Color(0xFF132729L) else Color(0xFFF8F7F2L)
private fun ink(night: Boolean) = if (night) Color(0xFFF4F2EAL) else Color(0xFF183535L)
private fun muted(night: Boolean) = if (night) Color(0xFFA4B9B6L) else Color(0xFF5D7370L)
private fun accent(night: Boolean) = if (night) Color(0xFF89D6BFL) else Color(0xFF176F61L)
private fun tint(night: Boolean) = if (night) Color(0xFF243F40L) else Color(0xFFE5EEE7L)

private fun readingTheme(night: Boolean) = ThemeData(
    colorScheme = ColorScheme.fromSeed(
        seedColor = accent(night), primary = accent(night), onPrimary = paper(night),
        brightness = if (night) Brightness.dark else Brightness.light,
        surface = paper(night), onSurface = ink(night)
    ),
    fontFamily = "ShelfSans",
    scaffoldBackgroundColor = paper(night),
    iconTheme = IconThemeData(size = 25.0, color = accent(night)),
    textTheme = TextTheme(
        titleLarge = TextStyle(fontSize = 22.0, fontWeight = FontWeight.w700, color = ink(night), height = 1.3)
    ),
    filledButtonTheme = FilledButtonThemeData(style = FilledButton.styleFrom(
        backgroundColor = accent(night), foregroundColor = paper(night),
        shape = RoundedRectangleBorder(borderRadius = BorderRadius.circular(16.0))
    ))
)

private fun UiScope.words(label: String, size: Int, color: Color, weight: FontWeight) {
    Text(label, style = TextStyle(fontFamily = "ShelfSans", height = 1.3))
        .fontSize(size).foregroundColor(color).fontWeight(weight)
}

private fun UiScope.toolbar(theme: ThemeData, night: Boolean, toggle: () -> Unit) {
    HStack {
        Icon(Icons.auto_stories_rounded)
        SizedBox(width = 9.0)
        Text("拾页").textStyle(theme.textTheme.titleLarge)
        Spacer()
        IconButton(
            tooltip = if (night) "切换日间" else "切换夜间",
            onPressed = toggle,
            icon = FlutterIcon(if (night) Icons.light_mode_outlined else Icons.dark_mode_outlined, size = 23.0, color = theme.colorScheme.onSurface)
        )
    }
}

private class Cover(val night: Boolean, val pages: Long) : View() {
    override fun body() = ui {
        ZStack {
            seascape(night, pages * 0.005).positionedFill()
            VStack(spacing = 8, alignment = CrossAxisAlignment.start) {
                words(if (pages == 200L) "阅 读 完 成" else "正 在 阅 读", 11, accent(night), FontWeight.w700)
                words("海风来信", 31, ink(night), FontWeight.w700)
                words("林屿  著", 14, muted(night), FontWeight.w500)
            }.positioned(left = 24, top = 24)
        }.frame(height = 246).cornerRadius(22)
    }
}

private fun FlexScope.progressTitle(night: Boolean, pages: Long) {
    words("阅读进度", 17, ink(night), FontWeight.w600)
    Spacer()
    words(if (pages == 200L) "已读完" else "剩余 ${200L - pages} 页", 14, muted(night), FontWeight.w500)
}

private fun UiScope.progress(night: Boolean, pages: Long, percent: Long) {
    HStack { progressTitle(night, pages) }
    SizedBox(height = 9.0)
    HStack {
        words("$pages", 39, ink(night), FontWeight.w700)
        SizedBox(width = 8.0)
        Text("/ 200 页").padding(0, 6).fontFamily("ShelfSans").fontSize(16)
            .foregroundColor(muted(night)).lineHeight(1.3).fontWeight(FontWeight.w500)
        Spacer()
        words("$percent%", 22, accent(night), FontWeight.w700)
    }
    SizedBox(height = 10.0)
    LinearProgressIndicator(value = pages * 0.005, minHeight = 10.0,
        backgroundColor = tint(night), color = accent(night), borderRadius = BorderRadius.circular(8.0))
}

private class Controls(val night: Boolean, val source: KMutableProperty0<Long>) : View() {
    private var step by source

    override fun body() = ui {
        val back: (() -> Unit)? = if (step == 0L) null else ({ step = if (step > 0L) step - 1L else 0L })
        HStack(spacing = 12, alignment = CrossAxisAlignment.stretch) {
            Button(action = back) {
                HStack(spacing = 5, mainAxisSize = MainAxisSize.min) {
                    Icon(Icons.remove_rounded, size = 18)
                    words("10 页", 15, muted(night), FontWeight.w600)
                }
            }.buttonStyle(FilledButton.styleFrom(
                backgroundColor = tint(night), foregroundColor = ink(night),
                disabledBackgroundColor = tint(night), disabledForegroundColor = muted(night)
            ))
            Button(action = { step = if (step == 20L) 0L else step + 1L }) {
                HStack(spacing = 7, mainAxisSize = MainAxisSize.min) {
                    Icon(if (step == 20L) Icons.restart_alt_rounded else Icons.add_rounded, size = 21)
                    words(if (step == 20L) "重新阅读" else "再读 10 页", 16, paper(night), FontWeight.w600)
                }
            }.expanded()
        }.frame(height = 56)
    }
}

private fun <T : Element> T.card(fill: Color): T =
    padding(19).decoration(BoxDecoration(color = fill, borderRadius = BorderRadius.circular(18.0)))

private fun UiScope.note(night: Boolean, line: String) {
    VStack(spacing = 9, alignment = CrossAxisAlignment.start) {
        HStack(spacing = 6) {
            Icon(Icons.bookmark_rounded)
            Text("书中摘句").fontSize(13).fontWeight(FontWeight.w600)
        }.iconTheme(IconThemeData(size = 16.0, color = accent(night)))
            .defaultTextStyle(TextStyle(color = accent(night), fontFamily = "ShelfSans", height = 1.3))
        words(line, 15, ink(night), FontWeight.w500)
    }.card(tint(night))
}

private class ReaderPage(val mode: KMutableProperty0<Boolean>) : View() {
    private var night by mode
    private var step by state(12L)
    private val pages get() = step * 10L
    private val percent get() = step * 5L
    private val excerpt by computed {
        if (pages < 100L) "风从信封的一角，吹进了这个夏天。" else
            if (pages < 150L) "等海面静下来，就能听见远方的回音。" else "灯塔亮起来时，归途也有了形状。"
    }
    private val theme by environment(Theme)

    override fun body() = ui {
        ScrollView {
            VStack(alignment = CrossAxisAlignment.stretch) {
                toolbar(theme, night) { night = !night }
                SizedBox(height = 20.0)
                Cover(night, pages)
                SizedBox(height = 28.0)
                progress(night, pages, percent)
                SizedBox(height = 24.0)
                Controls(night, ::step)
                SizedBox(height = 24.0)
                note(night, excerpt)
            }.padding(horizontal = 24, vertical = 22)
        }
    }
}

private class Reader : View() {
    private var night by state(false)

    override fun body() = MaterialApp(
        title = "拾页",
        debugShowCheckedModeBanner = false,
        theme = readingTheme(false),
        darkTheme = readingTheme(true),
        themeMode = if (night) ThemeMode.dark else ThemeMode.light,
        home = Scaffold(body = SafeArea(child = Center(child = Container(
            constraints = BoxConstraints(maxWidth = 468.0),
            child = ReaderPage(::night)
        ))))
    )
}

fun App(): Widget = Reader()
