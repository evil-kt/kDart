"""Integration checks for generation into an existing Flutter host."""
from pathlib import Path
import json
import shutil
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[1]
MANAGED = ["kflutter.dart", "kstate.dart", "kotlin.g.dart"]


def invoke(host, mode="generate", error=None, *, kernel=False):
    command = [sys.executable, ROOT / "kdart", "flutter", mode, host, "--offline"]
    if kernel:
        command.extend(["--backend", "kernel"])
    status = subprocess.run(command, cwd=ROOT, capture_output=True, text=True, encoding="utf-8")
    if error is None and status.returncode != 0 or error and (
        status.returncode == 0 or error not in status.stderr
    ):
        raise RuntimeError(status.stdout + status.stderr)


def run(host):
    lib = host / "lib"
    lib.mkdir()
    (lib / "src").mkdir()
    (host / "test").mkdir()
    (host / "kotlin").mkdir()
    for filename in ("pubspec.yaml", "pubspec.lock"):
        shutil.copyfile(ROOT / "examples/counter" / filename, host / filename)
    (host / "kdart.json").write_text(json.dumps(dict(
        name="host", layout="flutter", flutter=True, entry="main.dart",
        kotlin=["Panel.kt"], libraries=["kflutter.dart", "board.dart"])))
    files = {
        # A package: import to this very project must bind to staged libraries,
        # even if the real lib/ doesn't yet have a generated file.
        "lib/main.dart": """import 'package:kflutter_counter/kotlin.g.dart' as kt;
import 'package:kflutter_counter/board.dart';
import 'package:material_ui/material_ui.dart';
void main() => runApp(MaterialApp(home: Scaffold(body: kt.Panel(Board()))));
""",
        "lib/board.dart": """import 'package:material_ui/material_ui.dart';
import 'package:kflutter_counter/src/kflutter.dart';
part 'src/model.dart';
Widget nativeLabel(String value) => Text(caption(value));
""",
        "lib/src/kflutter.dart": "String caption(String v) => 'read $v';\n",
        "lib/src/model.dart": """part of '../board.dart';
class Board extends ChangeNotifier {
  String _label = 'A';
  String get label => _label;
  List<String> get entries => ['one', 'two'];
  void pick(String name) { _label = name; notifyListeners(); }
}
""",
        "kotlin/Panel.kt": """import dart.board.*
import kflutter.*
class Panel(val source: Board) : View() {
    private val model by observed(source)
    override fun body() = ui {
        VStack {
            nativeLabel(model.label)
            for (row in model.entries) { Button(row) { model.pick(row) } }
        }
    }
}
""",
        "test/host_test.dart": """import 'package:kflutter_counter/main.dart' as app;
import 'package:flutter_test/flutter_test.dart';
void main() {
  testWidgets('crosses the Kotlin and Dart boundary in both directions', (t) async {
    app.main();
    await t.pumpAndSettle();
    expect(find.text('read A'),findsOneWidget);
    await t.tap(find.text('two'));
    await t.pumpAndSettle();
    expect(find.text('read two'),findsOneWidget);
  });
}
""",
    }
    for path, data in files.items():
        (host / path).write_text(data, encoding="utf-8")
    handwritten = lib / "kstate.dart"
    handwritten.write_text("// User content\n")
    invoke(host, error="Refusing to replace a handwritten file")
    if "--kernel" in sys.argv:
        invoke(host, error="Conflicting handwritten Dart library", kernel=True)
    assert handwritten.read_text() == "// User content\n"
    handwritten.unlink()
    invoke(host, "test")
    for path, data in files.items():
        assert (host / path).read_text(encoding="utf-8") == data, path
    snapshot = {f: (lib / f).read_bytes() for f in MANAGED}
    links = host / "build/kdart/links.json"
    originals = links.read_bytes()
    resolved = {l["name"] for l in json.loads(originals)
                if l["target"]["path"] == "src/model.dart"}
    assert {"pick", "label", "entries"}.issubset(resolved), resolved
    print("PASS package imports, nested files, K2 member links, native widget and notifier rebuild")
    if "--kernel" in sys.argv:
        invoke(host, "test", kernel=True)
        assert snapshot == {f: (lib / f).read_bytes() for f in MANAGED}
        assert links.read_bytes() == originals
        assert json.loads((host / "build/kdart-kernel/flutter/links.json").read_bytes()) == json.loads(originals)
        print("PASS Kernel handles part files and keeps source outputs and links intact")
    (host / "kotlin/Panel.kt").write_text(files["kotlin/Panel.kt"].replace("pick(row)", "pick(12L)"))
    invoke(host, error="ARGUMENT_TYPE_MISMATCH")
    assert snapshot == {f: (lib / f).read_bytes() for f in MANAGED}
    assert links.read_bytes() == originals and not list(host.glob("kdart-stage-*"))
    print("PASS failed generation preserves host sources, generated libraries and reports")


def run_kotlin(host):
    """Generate a real Flutter entry and a secondary VM library with no pre-existing lib/."""
    for file in ("pubspec.yaml", "pubspec.lock"):
        shutil.copyfile(ROOT / "examples/counter" / file, host / file)
    config = dict(name="plain", layout="flutter", flutter=True, entry="main.dart", sdk=True,
                  kotlin=["Main.kt", "View.kt", "Data.kt"], libraries=["kflutter.dart"],
                  units={"main": ["Main.kt"], "data": ["Data.kt"]})
    (host / "kdart.json").write_text(json.dumps(config))
    source = host / "kotlin"
    source.mkdir()
    (source / "Main.kt").write_text("""import kflutter.View
import pub.flutter.widgets.WidgetsFlutterBinding
import pub.flutter.widgets.runApp

class Entry : View() {
    override fun body() = root()
}
fun main() {
    WidgetsFlutterBinding.ensureInitialized()
    runApp(Entry())
}
""")
    (source / "Data.kt").write_text("""import kdart.*
fun rowCount(label: String): Int = label.length
class Rows(private val cells: Map<String, Int>) {
    val position: (String) -> Int? = { key ->
        val id = key.trim()
        if (id.isEmpty()) null else cells[id]
    }
    suspend fun lookup(key: String): Int? = completed(position(key)).await()
}
""")
    (source / "View.kt").write_text("""import dart.kflutter.*
fun root(): Widget = MaterialApp(home = Scaffold(body = Text("row ${Rows(mapOf("a" to 2)).position("a")}")))
""")
    (host / "test").mkdir()
    (host / "test/entry_test.dart").write_text("""import 'package:kflutter_counter/main.dart' as app;
import 'package:kflutter_counter/data.g.dart';
import 'package:flutter_test/flutter_test.dart';
void main() {
  testWidgets('runs the Kotlin entry', (tester) async {
    app.main();
    await tester.pumpAndSettle();
    expect(find.text('row 2'), findsOneWidget);
  });
  test('nullable block values and suspension', () async {
    final rows = Rows({'item':7});
    expect(await rows.lookup(' item '), 7);
    expect(await rows.lookup(''), isNull);
    expect(await rows.lookup('absent'), isNull);
  });
}
""")
    if "--kernel" in sys.argv:
        invoke(host, "test", kernel=True)
        report = json.loads((host / "build/kdart-kernel/flutter/kernel-report.json").read_bytes())
        assert report["bodies"] > 0 and report["emittedDartBodies"] == 0
        assert not (host / "lib").exists()
        print("PASS Kotlin main, callbacks and async run with no generated lib/ directory")
        (host / "tool").mkdir()
        entry = host / "tool/probe.dart"
        entry.write_text("""import 'package:kflutter_counter/data.g.dart';
void main() { print(rowCount('book')); }
""")
        subprocess.run([sys.executable, ROOT / "kdart", "flutter", "build", host, "--target", "vm",
                        "--entry", "tool/probe.dart", "--backend", "kernel", "--offline"], cwd=ROOT, check=True)
        out = host / "build/kdart-kernel/vm-probe"
        links = json.loads((out / "links.json").read_bytes())
        link, = (item for item in links if item["name"] == "rowCount")
        use, target = link["use"], link["target"]
        assert (out / use["path"]).resolve() == entry
        assert entry.read_text()[use["start"]:use["end"]] == "rowCount"
        assert target["path"] == "Data.kt"
        assert (out / "Data.kt").read_text()[target["start"]:target["end"]].startswith("fun rowCount")
        assert not list(out.rglob("*.dart")) and not (host / "lib").exists()
        print("PASS tool entry references resolve from the published report into a secondary Kotlin unit")
    invoke(host, "test")
    lib = host / "lib"
    names = {*MANAGED, "main.dart", "data.g.dart"}
    assert {p.name for p in lib.iterdir()} == names
    snapshot = {p: (lib / p).read_bytes() for p in names}
    assert all(content.startswith(b"// Generated by kDart.") for content in snapshot.values())
    assert b"kflutter" not in snapshot["data.g.dart"]
    assert b"class Entry " in snapshot["main.dart"] and b"class Entry " not in snapshot["kotlin.g.dart"]
    print("PASS Kotlin-only host, cross-unit types, nullable callbacks and async result")
    for path in ("main.dart", "data.g.dart"):
        (lib / path).write_text("// owned by user")
        invoke(host, error="Refusing to replace a handwritten file")
        assert (lib / path).read_text() == "// owned by user"
        (lib / path).write_bytes(snapshot[path])
    config["units"]["data"].append("Main.kt")
    (host / "kdart.json").write_text(json.dumps(config))
    invoke(host, error="disjoint subset")
    assert snapshot == {p: (lib / p).read_bytes() for p in names}
    print("PASS Kotlin entry and secondary units protect handwritten files and reject duplicate ownership")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(prefix="kdart-host-") as tmp:
        run(Path(tmp).resolve())
    with tempfile.TemporaryDirectory(prefix="kdart-source-") as tmp:
        run_kotlin(Path(tmp).resolve())
