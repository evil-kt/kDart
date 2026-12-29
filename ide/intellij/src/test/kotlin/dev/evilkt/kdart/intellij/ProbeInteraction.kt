package dev.evilkt.kdart.intellij

import com.intellij.openapi.application.ApplicationManager
import com.intellij.util.ui.JBUI
import dev.evilkt.kmr.intellij.PreviewPanel
import java.awt.Component
import java.awt.KeyboardFocusManager
import java.awt.event.*
import java.awt.image.BufferedImage
import java.io.File
import java.text.AttributedString
import javax.imageio.ImageIO
import kotlin.math.roundToInt

/** The same Swing events as the tool window receives. No desktop automation or application hooks. */
internal fun checkInteraction(panel: PreviewPanel, report: String) {
    val app = ApplicationManager.getApplication()
    lateinit var view: Component
    app.invokeAndWait { view = panel.components.single { it.javaClass.simpleName == "Surface" } }
    fun frame() = checkNotNull(panel.currentImage) { panel.message }
    fun save(name: String, image: BufferedImage = frame()) {
        ImageIO.write(image, "png", File("$report-$name.png"))
    }
    fun saveIde(name: String) {
        if (!app.isHeadlessEnvironment) app.invokeAndWait {
            val root = javax.swing.SwingUtilities.getRootPane(panel)
            val image = BufferedImage(root.width, root.height, BufferedImage.TYPE_INT_RGB)
            val g = image.createGraphics()
            try { root.printAll(g) } finally { g.dispose() }
            save("$name-ide", image)
        }
    }
    fun waitFor(label: String, matches: (BufferedImage) -> Boolean) {
        val until = System.nanoTime() + 6_000_000_000L
        while (System.nanoTime() < until) {
            if (matches(frame())) {
                println("PASS preview $label")
                return
            }
            Thread.sleep(24)
        }
        save("failed")
        error("No $label in preview, ${panel.message}")
    }
    fun pointer(x: Int, y: Int, wheel: Double? = null, horizontal: Boolean = false) {
        app.invokeAndWait {
            val scale = minOf((view.width - JBUI.scale(20)) / 390.0, (view.height - JBUI.scale(20)) / 760.0)
            val px = (view.width / 2.0 + (x - 195) * scale).roundToInt()
            val py = (view.height / 2.0 + (y - 380) * scale).roundToInt()
            val time = System.currentTimeMillis()
            if (wheel == null) {
                for (type in listOf(MouseEvent.MOUSE_PRESSED, MouseEvent.MOUSE_RELEASED)) {
                    view.dispatchEvent(MouseEvent(view, type, time, 0, px, py, 1, false, MouseEvent.BUTTON1))
                }
            } else {
                val mods = if (horizontal) InputEvent.SHIFT_DOWN_MASK else 0
                val event = MouseWheelEvent(view, MouseEvent.MOUSE_WHEEL, time, mods, px, py, 0, 0, 0, false,
                    MouseWheelEvent.WHEEL_UNIT_SCROLL, 3, wheel.toInt(), wheel)
                view.dispatchEvent(event)
                check(event.isConsumed)
            }
        }
    }
    // Exercise the IDE focus manager without bringing the test JVM to the
    // front of the user's desktop. Model activation on the local AWT queue,
    // then require real focus ownership before posting any keyboard event.
    fun focusForInput() {
        if (app.isHeadlessEnvironment || view.isFocusOwner) return
        app.invokeAndWait {
            val window = javax.swing.SwingUtilities.getWindowAncestor(view)
            val queue = view.toolkit.systemEventQueue
            if (!window.isFocused) queue.postEvent(WindowEvent(window, WindowEvent.WINDOW_GAINED_FOCUS))
            if (!view.isFocusOwner) queue.postEvent(FocusEvent(view, FocusEvent.FOCUS_GAINED))
        }
        val until = System.nanoTime() + 2_000_000_000L
        while (!view.isFocusOwner && System.nanoTime() < until) Thread.sleep(20)
    }
    fun key(code: Int, char: Char = KeyEvent.CHAR_UNDEFINED) {
        focusForInput()
        app.invokeAndWait {
            val manager = KeyboardFocusManager.getCurrentKeyboardFocusManager()
            fun send(id: Int, vk: Int) {
                val event = KeyEvent(view, id, System.currentTimeMillis(), 0, vk, char)
                if (app.isHeadlessEnvironment) manager.redispatchEvent(view, event)
                else {
                    check(view.isFocusOwner) { "Focus left preview before $vk" }
                    view.toolkit.systemEventQueue.postEvent(event)
                }
            }
            if (char != KeyEvent.CHAR_UNDEFINED) send(KeyEvent.KEY_TYPED, KeyEvent.VK_UNDEFINED)
            else {
                send(KeyEvent.KEY_PRESSED, code)
                send(KeyEvent.KEY_RELEASED, code)
            }
        }
    }
    fun BufferedImage.dark(x: Int, y: Int) = (getRGB(x,y) and 255) < 100
    fun BufferedImage.ink(x: Int, y: Int, width: Int, height: Int) =
        (x until x + width).sumOf { col -> (y until y + height).count { row -> dark(col, row) } }
    fun BufferedImage.reader() = ink(16, 90, 350, 550) > 4800 && ink(145, 710, 100, 44) > 80
    fun animate(name: String, action: () -> Unit) {
        val before = frame()
        var last = before
        val pictures = mutableListOf<BufferedImage>()
        action()
        val until = System.nanoTime() + 700_000_000L
        while (System.nanoTime() < until) {
            val current = frame()
            if (current !== last) {
                pictures.add(current)
                last = current
            }
            Thread.sleep(4)
        }
        val motion = pictures.distinctBy { image ->
            var hash = 0
            for (x in 20..370 step 7) for (y in 70..687 step 7) hash = 31 * hash + image.getRGB(x, y)
            hash
        }
        println("PREVIEW $name ${motion.size} distinct frames")
        save("$name-end")
        check(motion.size >= 4) { "$name animation missing" }
        save(name, motion[motion.size / 2])
        if (name == "curl") {
            val sequence = File("$report-curl-frames")
            sequence.mkdirs()
            val frames = listOf(before) + motion
            frames.forEachIndexed { index, image -> ImageIO.write(image, "png", File(sequence, "$index.png")) }
            File(sequence, "count").writeText(frames.size.toString())
        }
    }

    if (!frame().dark(2, 2)) {
        pointer(351, 32)
        waitFor("dark theme") { it.dark(2, 2) }
        Thread.sleep(320)
    }
    save("click")
    pointer(305, 32)
    waitFor("light theme") { !it.dark(2, 2) }
    Thread.sleep(420)
    pointer(185, 690)
    waitFor("trial shelf") { it.ink(145, 362, 100, 130) > 8000 }
    Thread.sleep(350)
    save("shelf")
    saveIde("shelf")
    pointer(190, 507, 4.25)
    waitFor("vertical scroll") { it.ink(144, 310, 100, 36) > 2100 }
    save("scroll")
    pointer(118, 85)
    Thread.sleep(250)
    focusForInput()
    app.invokeAndWait {
        val window = javax.swing.SwingUtilities.getWindowAncestor(view)
        println("PREVIEW focus " + view.isFocusOwner + " window=" + window?.isFocused + " owner=" +
            KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner?.javaClass?.name)
        check(app.isHeadlessEnvironment || view.isFocusOwner) { "Preview did not get keyboard focus" }
        val event = InputMethodEvent(view, InputMethodEvent.INPUT_METHOD_TEXT_CHANGED,
            AttributedString("湖心").iterator, 2, null, null)
        view.dispatchEvent(event)
        check(event.isConsumed)
    }
    fun match(image: BufferedImage) = image.ink(17, 186, 106, 151) > 1600 && image.ink(150, 178, 222, 430) < 50
    waitFor("IME single match", ::match)
    save("search")
    key(KeyEvent.VK_Q, 'q')
    waitFor("typed no matches") { it.ink(17, 188, 82, 145) < 20 }
    key(KeyEvent.VK_BACK_SPACE)
    waitFor("backspace restores single match", ::match)
    pointer(68, 280)
    waitFor("reader") { it.reader() }
    Thread.sleep(450)
    save("reader")
    focusForInput()
    saveIde("reader")
    key(KeyEvent.VK_RIGHT)
    waitFor("next chapter") { it.ink(191, 76, 44, 32) > 35 && it.reader() }
    Thread.sleep(280)
    animate("pageDown") { key(KeyEvent.VK_PAGE_DOWN) }
    animate("pageUp") { key(KeyEvent.VK_PAGE_UP) }
    pointer(353, 28)
    waitFor("settings") { it.ink(314, 630, 20, 31) > 170 }
    Thread.sleep(420)
    pointer(58, 580)
    Thread.sleep(260)
    pointer(348, 316)
    Thread.sleep(500)
    animate("curl") { pointer(204, 468, 3.5, true) }
    key(KeyEvent.VK_ESCAPE)
    waitFor("back to filtered shelf", ::match)
    save("back")

    // Resize and replace the engine while keeping this same tool window and socket.
    val controls = panel.components.filterIsInstance<javax.swing.JPanel>().first {
        it.components.any { component -> component is javax.swing.JComboBox<*> }
    }
    val sizes = controls.components.filterIsInstance<javax.swing.JComboBox<*>>().single()
    app.invokeAndWait { sizes.selectedIndex = 1 }
    waitFor("resize") { it.width == 768 && it.height == 800 }
    app.invokeAndWait { sizes.selectedIndex = 0 }
    waitFor("restore size") { it.width == 390 && it.height == 760 }
    app.invokeAndWait {
        controls.components.filterIsInstance<javax.swing.JButton>().single { it.text == "重启" }.doClick()
    }
    val deadline = System.nanoTime() + 60_000_000_000L
    while (!panel.message.startsWith("已连接") && System.nanoTime() < deadline) Thread.sleep(80)
    check(panel.message.startsWith("已连接")) { "No connection after restart: " + panel.message }
    waitFor("reconnected engine") { it.width == 390 && it.height == 760 && it.ink(23, 612, 335, 35) > 8000 }
    Thread.sleep(250)
    pointer(185, 690)
    waitFor("input after restart") { it.ink(145, 362, 100, 130) > 8000 }
}
