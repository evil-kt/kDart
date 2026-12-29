package transparent

import dart.math.max
import kflutter.*
import local.items.Inset
import local.items.Item
import local.items.StoryTile
import local.items.first as firstItem
import pub.characters.Characters
import pub.cupertino_ui.CupertinoActivityIndicator
import pub.cupertino_ui.CupertinoButton
import pub.cupertino_ui.CupertinoSlidingSegmentedControl
import pub.flutter.widgets.Widget
import pub.material_ui.AppBar
import pub.material_ui.Column
import pub.material_ui.EdgeInsets
import pub.material_ui.LayoutBuilder
import pub.material_ui.ListView
import pub.material_ui.MaterialApp
import pub.material_ui.Padding
import pub.material_ui.Row
import pub.material_ui.SafeArea
import pub.material_ui.Scaffold
import pub.material_ui.SizedBox
import pub.material_ui.Stack
import pub.material_ui.Text as LabelText

class Parts(val child: Widget) {
    fun label(value: String): Widget = LabelText(value)
}

class Panel(val parts: Parts, val stable: Widget) : View() {
    private var selected by state("A")

    override fun body() = ui {
        val local = parts.label("local: $selected")
        Column(spacing = if (selected == "A") 12.0 else 10.0) {
            Row {
                LabelText("Static")
                stable.padding(2)
                parts.child
                parts.label(selected).expanded()
            }
            Stack {
                SizedBox.square(dimension = 18.0)
                CupertinoActivityIndicator(radius = if (selected == "A") 17.0 else 24.0).positionedFill()
            }
            CupertinoSlidingSegmentedControl<String>(
                children = mapOf("A" to LabelText("Alpha"), "B" to LabelText("Beta")),
                groupValue = selected,
                onValueChanged = { value -> selected = value ?: "A" })
            CupertinoButton.filled(onPressed = { selected = "B" }) {
                Text("Select").bold()
            }
            when (selected) {
                "A" -> LabelText("first")
                else -> Text("second").bold()
            }
            LayoutBuilder { _, box -> Text(if (box.maxWidth > 0.0) "sized" else "empty") }
            Inset {
                StoryTile {
                    heading { Text("Local").bold() }
                    content { Padding(padding = EdgeInsets.all(2.0)) { local } }
                }
            }
            Row {
                LabelText("Fixed")
                if (selected == "B") Text("Extra")
            }
            SizedBox(height = 70.0) {
                ListView.builder(itemCount = 2) { _, index ->
                    Text("row $index: $selected").singleLine()
                }
            }
        }
    }
}

fun imported(): String {
    val item = Item(firstItem(listOf("Kotlin", "Dart")))
    val count = max(Characters("A").length, 2)
    return item.read(enabled = true) + count.toString()
}

fun App(): Widget = MaterialApp {
    home {
        Scaffold {
            appBar {
                AppBar {
                    title { Text("Imports") }
                    actions { LabelText("Done") }
                }
            }
            body {
                SafeArea {
                    Padding(padding = EdgeInsets.all(12.0)) {
                        Panel(Parts(LabelText("Member")), LabelText("Stable"))
                    }
                }
            }
        }
    }
}
