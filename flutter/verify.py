"""Check the example's resolved SDK targets and reject invalid Kotlin calls through the KMR CLI."""
import json
from pathlib import Path
import os
import shutil
import subprocess
from tempfile import TemporaryDirectory

ROOT = Path(__file__).resolve().parents[1]
module = ROOT / "build/programs/reader/lib"
java = Path(os.environ["JAVA_HOME"]) / "bin/java" if "JAVA_HOME" in os.environ else "java"

def check(condition, detail):
    if not condition:
        raise RuntimeError(detail)
    print("PASS", detail)

report = json.loads((module / "verified.json").read_text())
calls = report["calls"]
for name, library in [("Column", "package:flutter/"), ("Text", "package:flutter/"),
                      ("FilledButton", "package:material_ui/"), ("App", "kotlin.g.dart")]:
    check(any(c["name"] == name and c["to"].startswith(library) for c in calls),
          f"Analyzer resolved {name} in {library}")

original = (module / "Reader.kt").read_bytes()
snapshot = json.loads((module / "fir.json").read_text())
properties = {p["origin"]["start"]: p for p in snapshot["properties"] if p["origin"]["path"] == "Reader.kt"}
targets = [properties[r["target"]["start"]] for r in snapshot["propertyReferences"]
           if r["use"]["path"] == "Reader.kt" and r["type"]["writable"] and not r["type"]["receivers"]]
check({p["name"] for p in targets} == {"night", "step"} and
      all(p["delegate"]["setValue"]["callable"] == "kflutter.StateValue.setValue" for p in targets),
      "K2 links both Reader references to their owning private delegates")
check(any(p["name"] == "pages" and p["explicitGetter"] for p in properties.values()),
      "derived page count is a getter")
source = """import dart.kflutter.*
fun wrongArgument() = Text(42L)
fun wrongChildren() = Column(children = listOf("text"))
fun missingParameter() = FilledButton(child = Text("label"))
fun unknownParameter() = SizedBox(spacing = 10.0)
fun invalidCallback() = IconButton(onPressed = 2L, icon = Text("x"))
"""

# The negative cases use SDK calls that the real reader never imports. Ask
# Analyzer to include those symbols in a private overlay, leaving the build intact.
overlay = TemporaryDirectory(prefix="verify-", dir=module.parent)
overlay_lib = Path(overlay.name)
for entry in module.iterdir():
    if entry.is_file() and entry.suffix in (".dart", ".kt", ".json"):
        shutil.copy2(entry, overlay_lib / entry.name)
request = json.loads((module / "analyzer.json").read_bytes())["request"]
request["wildcardNames"]["dart.kflutter"].extend(["Column", "Expanded", "Positioned", "ButtonStyle", "IconThemeData"])
request["selectors"].extend(["loose", "primary", "scaffoldBackgroundColor", "onSurfaceVariant"])
(overlay_lib / "imports-request.json").write_text(json.dumps(request))
sdk = Path(os.environ.get("DART_SDK", ROOT / ".tools/dart-sdk"))
dart = str(sdk / "bin/dart") if (sdk / "bin/dart").is_file() else "dart"
extra = json.loads(subprocess.check_output(
    [dart, ROOT / "build/analyzer.dill", overlay_lib, "discover", "kflutter.dart", "cover.dart"]))
(overlay_lib / "analyzer.json").write_text(json.dumps(extra, ensure_ascii=False))

def analyze(text, expected_exit):
    proc = subprocess.run([java, "-cp", str(ROOT / "build/install/kdart/lib/*"),
                           "dev.evilkt.kmr.jvm.MainKt", "--overlay", overlay_lib / "kmr.json"],
                          input=json.dumps({"Reader.kt": text}), capture_output=True, text=True)
    if not proc.stdout.strip():
        raise RuntimeError(proc.stderr or f"KMR exited {proc.returncode} without a report")
    diagnostics = json.loads(proc.stdout)["diagnostics"]
    if proc.returncode != expected_exit:
        raise RuntimeError(proc.stderr or diagnostics)
    return [d for d in diagnostics if d["error"]]


def reject_invalid_calls(text):
    errors = analyze(text, 1)
    for line, declaration in enumerate(text.splitlines(), 1):
        if not declaration.startswith("fun "):
            continue
        here = [d for d in errors if d["span"]["path"] == "Reader.kt"
                and text[:d["span"]["start"]].count("\n") + 1 == line]
        check(bool(here), f"K2 rejects {declaration.split('(')[0]}")


reject_invalid_calls(source)
positive = """import dart.kflutter.*
import kflutter.*
import kflutter.Element
private fun <S : Element> S.card(): S = padding(8).cornerRadius(12)
fun valid() = ui {
    val label: Label = Text("title").card().bold()
    val button: ButtonElement = Button("save") {}.card().buttonStyle(ButtonStyle())
}
"""
check(not analyze(positive, 0), "generic modifiers preserve Label and ButtonElement")
reject_invalid_calls("""import kflutter.*
fun badLabel() = ui { Text("title").centered().buttonStyle(TODO()) }
fun badButton() = ui { Button("save") {}.padding(8).fontSize(12) }
fun noScope() = VStack { }
fun wrongNode() = ui { node(false) }
""")
layout = """import dart.kflutter.*
import kflutter.*
private fun FlexScope.cell() { Text("cell").padding(2).expanded(2) }
private fun StackScope.badge() { Text("pin").positioned(left = 8, top = 4) }
fun layout() = ui {
    HStack { cell(); Text("flex").flexible(fit = FlexFit.loose); Spacer(2) }
    ZStack { badge(); Text("fill").positionedFill() }
    Themed { theme ->
        Text("heading", style = theme.textTheme.titleLarge).foregroundColor(theme.colorScheme.primary)
    }
}
"""
check(not analyze(layout, 0), "layout fragments and native ThemeData getters")
reject_invalid_calls("""import dart.kflutter.*
import kflutter.*
fun stackInFlex() = ui { HStack { Text("x").positioned(top = 8) } }
fun flexInStack() = ui { ZStack { Text("x").expanded() } }
fun outerFlexLeak() = ui { HStack { ZStack { Text("x").flexible() } } }
fun leakedButton() = ui { HStack { Button(action = {}) { Text("x").expanded() } } }
fun invalidGap() = ui { ScrollView { Spacer() } }
fun paddedParentData() = ui { HStack { Text("x").expanded().padding(8) } }
fun doubleParentData() = ui { ZStack { Text("x").positionedFill().positioned(top = 2) } }
fun textAsButtonStyle() = ui { Button("x") {}.buttonStyle(TextStyle()) }
fun buttonAsTextStyle() = ui { Text("x").textStyle(ButtonStyle()) }
fun wrongTheme() = ui { VStack { }.theme(IconThemeData()) }
fun readOnlyTheme() = ui { Themed { theme -> theme.scaffoldBackgroundColor = Color(0L) } }
""")

reject_invalid_calls("""import kflutter.*
import kotlin.reflect.*
val title = "Title"
var checked = false
val account = environmentKey<String>()
fun immutable() = ui { TextField("Name", ::title) }
fun wrongValue() = ui { TextField("Name", ::checked) }
fun snapshotOnly() = ui { Toggle("Toggle", checked) }
fun readOnlyHandle(value: KProperty0<Boolean>) = ui { Toggle("Toggle", value) }
fun wrongEnvironment() = ui { Text("text").environment(account, true) }
""")

positive_signals = """import kflutter.*
class Book : Observable() {
    var pages by observable(0)
    val twice by computed { pages * 2L }
}
class Screen(val external: ValueListenable<Long>) : View() {
    private val book by observed { Book() }
    private val goal by observed(external)
    private var label by state("")
    init {
        watch(book::pages) { next, old -> label = "$old -> $next" }
        effect(::goal) { onDispose { label = "" } }
    }
    override fun body() = ui { Text(label) }
}
"""
check(not analyze(positive_signals, 0), "notifiers, computed, watch and effect share real K2 declarations")
reject_invalid_calls("""import kflutter.*
class Panel : View() {
    private var count by state(0)
    private val doubled by computed { count * 2L }
    private val source by observed { Data() }
fun computedWrite() { doubled = 2L }
fun observedWrite() { source = Data() }
fun unrelatedSource() { observed(42L) }
fun snapshotWatch() { watch(count) { new: Long, old: Long -> } }
fun cleanupOutsideEffect() { onDispose { } }
    override fun body() = ui { Text("OK") }
}
class Data : Observable()
""")

dynamic = """import kflutter.*
import dart.kflutter.*
class Example : kflutter.View() {
    private var count by state(0)
    override fun body() = ui {
        HStack { Dynamic { Text("$count") }.expanded() }
        ZStack { Dynamic { if (count > 0L) { Text("active") } }.positionedFill() }
        Text { "$count" }.bold().foregroundColor { Color(0xff123456L) }
    }
}
"""
check(not analyze(dynamic, 0), "typed Dynamic, outer placement and text/color bindings")
reject_invalid_calls("""import kflutter.*
fun dynamicFlexLeak() = ui { HStack { Dynamic { Text("wrong").expanded() } } }
fun dynamicStackLeak() = ui { ZStack { Dynamic { Text("wrong").positionedFill() } } }
fun dynamicIsNotLabel() = ui { Dynamic { Text("wrong") }.bold() }
fun dynamicBadText() = ui { Text { true } }
fun dynamicBadColor() = ui { Text("x").foregroundColor { 1L } }
""")

# Parent data and conflicting axes require the resolved constructor and layout context.
def reject_lowering(body, expected):
    with TemporaryDirectory(prefix="layout-") as temp:
        folder = Path(temp)
        for filename in ("kmr.json", "analyzer.json"):
            (folder / filename).write_bytes((overlay_lib / filename).read_bytes())
        (folder / "Reader.kt").write_text("import dart.kflutter.*\nimport kflutter.*\nfun App() = ui { " + body + " }")
        result = subprocess.run([java, "-cp", str(ROOT / "build/install/kdart/lib/*"),
                                 "dev.evilkt.kdart.MainKt", folder], capture_output=True, text=True)
        if result.returncode != 2 or "Reader.kt:3:" not in result.stderr or expected not in result.stderr:
            raise RuntimeError(result.stderr or "Expected a lowering error")
        check(not (folder / "kotlin.g.dart").exists(), "lowering rejects " + expected)


reject_lowering("ZStack { Expanded(child = SizedBox()) }", "Expanded requires")
reject_lowering("HStack { Positioned(child = SizedBox()) }", "Positioned requires")
reject_lowering('ZStack { Text("x").positioned(top = 1, bottom = 2, height = 3) }', "at most two")
reject_lowering("HStack { Dynamic { Expanded(child = SizedBox()) } }", "Expanded requires")
check((module / "Reader.kt").read_bytes() == original, "in-memory checks leave Kotlin untouched")

overlay.cleanup()
