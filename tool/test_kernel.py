"""End-to-end regression tests. Requires the pinned SDK packages and Node.js."""
import json
from pathlib import Path
import shutil
import sys
import tempfile

from test import ROOT, SAMPLE, DART, check, digest, invoke


def cli(*args, error=None):
    return invoke(ROOT / "kdart", *args, "--offline", error=error)


def product(name, target):
    out = ROOT / "build/kernel" / name / target
    report = json.loads((out / "kernel-report.json").read_text())
    check(report["backend"] == "kernel" and report["verified"]
          and report["expectedBodies"] == report["bodies"] > 0
          and report["binary"]["byFile"] == report["byFile"] and report["binary"]["bodies"] == report["bodies"]
          and report["writer"] == "kotlin" and report["binaryFormat"] == 141
          and report["emittedDartBodies"] == report["emittedDartDeclarations"] == 0
          and report["constructors"] == report["binary"]["constructors"]
          and not list(out.glob("*.dart")),
          f"{name} {target} has verified Kotlin bodies and no application Dart sources")
    for file in ("app.dill", "module.dill"):
        # Binary Kernel component magic, not a source file renamed to .dill.
        check((out / file).read_bytes()[:4] == bytes.fromhex("90abcdef"), f"{file} is a Kernel binary")
    return out, report


def paired(project, name, expected, *, kotlin_main):
    before = digest(project)
    for target in ("vm", "js"):
        result = cli("test", project, "--backend", "kernel", "--target", target)
        out, report = product(name, target)
        check(expected in result and report["direct"] and report["kotlinMain"] is kotlin_main,
              f"{name} {target} uses the Kotlin writer with the expected entry")
        plan = json.loads((out / "kernel.json").read_text())
        check(plan["schema"] == 2 and plan["bodies"] and plan["locations"],
              "independent signatures, code and source locations")
        if target == "js":
            mapping = json.loads((out / "app.js.map").read_text())
            check(any(s in report["active"] for s in mapping["sources"]), "dart2js maps to Kotlin sources")
    check(digest(project) == before, "source tree unchanged")


def binary_inputs():
    client = ROOT / "examples/kernel-consumer"
    result = cli("test", client)
    out, report = product("page_consumer", "vm")
    check("卡片 · 正文 · 第 6 页" in result and report["byFile"] == {"Main.kt": 1},
          "two Kotlin modules with separate Main.kt and distinct entry points")
    check(report["binaryImports"]["pages"] == "package:page_turns/kotlin.g.dart",
          "consumer binds to the producer's canonical library URI")
    with tempfile.TemporaryDirectory() as tmp:
        project = Path(tmp)
        config = project / ".dart_tool/package_config.json"
        config.parent.mkdir()
        config.write_text(json.dumps(dict(configVersion=2, packages=[
            dict(name="books", rootUri="../", packageUri="./", languageVersion="3.13")
        ])))
        source = project / "data.dart"
        facade = project / "public.dart"
        facade.write_text("export 'data.dart' hide hidden;\nvoid main() {}\n")
        source.write_text("""
int hidden() => 123;
class Box<T> {
  final T value;
  Box(this.value);
  R map<R>(R Function(T) f) => f(value);
  T? item({bool visible = true}) => visible ? value : null;
}
T bounded<T extends num>(T value) => value;
Box<T> pack<T>(T item) => Box(item);
bool typed<T>(Box<T> box) => box is Box<int> && T == int;
class Page {
  final String title;
  int position;
  Page(this.title, {this.position = 1});
  int move(int amount) => position += amount;
  int get displayed => position + 1;
}
int hits = 0;
Page? lookup(int id) => id == 1 ? Page('书') : null;
int transform(Page page, int Function(int) f) => f(page.position);
void main() { throw 'Dependency has the wrong entry'; }
""", encoding="utf-8")
        binary = project / "data.dill"
        invoke(DART, "compile", "kernel", "--no-link-platform", "--no-embed-sources",
               "--packages=" + str(config), facade, "-o", binary)
        facade.unlink()
        source.unlink()
        spec = dict(name="no_dart_source", backend="ir", libraries=[], kotlin=["Main.kt"],
                    kernelLibraries={"books": {"path": "data.dill", "uri": "package:books/public.dart"}})
        (project / "kdart.json").write_text(json.dumps(spec))
        main = project / "Main.kt"
        main.write_text("""
import dart.books.*
fun main() {
    val book = lookup(1L) ?: return
    val page = Page("故事", position = 3L)
    page.position += book.move(1L)
    hits = transform(page) { it + 1L }
    println("${book.title} ${page.title} ${page.displayed} $hits")
    val boxed = Box(3L)
    val next = boxed.map { it + 2L }
    val chapter: Box<Long> = pack(bounded(next))
    val label = chapter.map { "第 " + it }
    val lost = boxed.item(false) ?: -1L
    println("$label $lost ${typed(boxed)}")
}
""", encoding="utf-8")
        result = cli("test", project)
        out, report = product(spec["name"], "vm")
        check("书 故事 6 6" in result and "books" in report["dependencyHashes"],
              "source-free CFE library, constructor, field, getter, function, closure and global writeback")
        check("第 5 -1 true" in result and "hidden" not in (out / "bindings/books.kt").read_text(),
              "a re-export preserves generic classes, inferred methods, bounds, instantiated callbacks and visibility")
        declarations = {e["to"]["key"] for e in json.loads((out / "kernel.json").read_text())["dependencies"]
                        if e["to"]["module"] == "dart:kernel"}
        check({"package:books/data.dart::Page", "package:books/data.dart::Page::@constructors::",
               "package:books/data.dart::Page::@methods::move", "package:books/data.dart::@methods::lookup"}
              <= declarations, "binary dependencies use precise defining symbols instead of facade names")
        links = json.loads((out / "links.json").read_text())
        check(any(item["name"] == "Page" and item["target"]["path"].endswith("data.dart") for item in links),
              "the binary constructor resolves to its original declaring library")
        last = digest(out)
        valid = main.read_text()
        main.write_text(valid.replace("bounded(next)", 'bounded("no")'))
        cli("check", project, error=["Main.kt:", "MISMATCH"])
        main.write_text(valid.replace("book.move(1L)", 'book.move("x")'))
        cli("check", project, error=["Main.kt:", "ARGUMENT_TYPE_MISMATCH"])
        data = bytearray(binary.read_bytes())
        data[7] ^= 1
        binary.write_bytes(data)
        cli("check", project, error=["Unsupported Kernel format"])
        check(digest(out) == last, "foreign type and binary version errors preserve published output")


def generic_output():
    with tempfile.TemporaryDirectory() as tmp:
        producer = Path(tmp) / "producer"
        producer.mkdir()
        (producer / "kdart.json").write_text(json.dumps(dict(
            name="typed_boxes", backend="kernel", libraries=[], kotlin=["Box.kt", "Main.kt"])))
        (producer / "Box.kt").write_text("""
package boxes
open class Box<T>(val item: T) {
    fun first() = item
    fun <R> map(f: (T) -> R) = Box(f(item))
    private fun <A> relay(value: A) = value
    fun copy() = Box(relay(item))
}
class IntBox(item: Long) : Box<Long>(item)
fun <T> create(item: T) = Box(item)
fun <N : Number> keep(value: N): N = value
fun <X, Y> applyOnce(box: Box<X>, f: (X) -> Y) = box.map(f).first()
""")
        (producer / "Main.kt").write_text("""
package boxes
fun main() {
    val label = create(4L).map { it + 1L }.map { "页 " + it }
    val text = applyOnce(label) { it + "!" }
    val n = IntBox(10L).copy().first()
    val missing = Box<String?>(null).copy().first() ?: "空"
    println("$text / ${keep(n)} / $missing")
}
""", encoding="utf-8")
        paired(producer, "typed_boxes", "页 5! / 10 / 空", kotlin_main=True)
        client = Path(tmp) / "consumer"
        client.mkdir()
        module = ROOT / "build/kernel/typed_boxes/vm/module.dill"
        (client / "kdart.json").write_text(json.dumps(dict(
            name="typed_consumer", backend="kernel", kotlin=["Main.kt"], libraries=[],
            kernelLibraries={"boxes": {"uri": "package:typed_boxes/kotlin.g.dart", "path": str(module),
                                       "show": ["Box", "IntBox", "create", "applyOnce", "keep"]}})))
        (client / "Main.kt").write_text("""
import dart.boxes.*
fun main() {
    val box = create(5L)
    val title = Box("标题").map { it + "!" }.first()
    val result = applyOnce(box) { it + 2L }
    val child = IntBox(43L)
    val parent: Box<Long> = child
    val next = child.map { it + 1L }.first()
    println("$title / ${keep(result)} / ${parent.copy().first()} / $next")
}
""", encoding="utf-8")
        check("标题! / 7 / 43 / 44" in cli("test", client),
              "K2 consumes generic Kotlin declarations and inherited members through a binary alone")
        caller = Path(tmp) / "caller"
        caller.mkdir()
        (caller / "kdart.json").write_text(json.dumps(dict(
            name="typed_reverse", backend="ir", libraries=[], kotlin=["Box.kt"])))
        shutil.copyfile(producer / "Box.kt", caller / "Box.kt")
        (caller / "main.dart").write_text("""
import 'kotlin.g.dart' as kt;
void main() {
  final v = kt.create(4);
  final kt.Box<int> box = v.map((n) => n + 1);
  final text = kt.applyOnce(box, (int n) => '页 $n');
  final maybe = kt.Box<String?>(null);
  if (kt.IntBox(17).copy().first() != 17 || maybe.first() != null || v.copy().first() != 4) {
    throw StateError('invalid type arguments');
  }
  print('Dart $text ${kt.keep(10)}');
}
""", encoding="utf-8")
        paired(caller, "typed_reverse", "Dart 页 5 10", kotlin_main=False)


def mixed():
    paired(SAMPLE, "shelf", "same object: true\ncallbacks: 43 / 84\nmissing: 未找到", kotlin_main=False)
    out = ROOT / "build/kernel/shelf/vm"
    with tempfile.TemporaryDirectory(prefix="kdart-relocation-") as tmp:
        relocated = Path(tmp) / "another path"
        shutil.copytree(SAMPLE, relocated)
        original = {name: (out / name).read_bytes() for name in ("kernel.json", "module.dill", "app.dill")}
        cli("check", relocated, "--backend", "kernel")
        check(all((out / file).read_bytes() == data for file, data in original.items()),
              "moving a mixed project preserves the entire published Kernel component")
    verified = json.loads((out / "verified.json").read_text())
    calls = {(r["from"], r["to"], r["name"]) for r in verified["calls"]}
    check({("main.dart", "kotlin.g.dart", "summary"), ("catalog.dart", "kotlin.g.dart", "progress")} <= calls,
          "CFE and the Kotlin Kernel reader resolve the Dart to Kotlin half of the import cycle")
    links = json.loads((out / "links.json").read_text())
    # A link records the name written at the use site, which can be an alias.
    def extract(span):
        data = (SAMPLE / span["path"]).read_text(encoding="utf-8").encode("utf-16-le")
        return data[2 * span["start"]:2 * span["end"]].decode("utf-16-le")

    check(any(x["name"] == "findBook" and x["use"]["path"] == "Shelf.kt"
              and x["target"]["path"] == "catalog.dart" and extract(x["use"]) == "findBook"
              and extract(x["target"]) == "lookup" for x in links)
          and any(x["name"] == "progress" and x["use"]["path"] == "catalog.dart"
                  and x["target"]["path"] == "Shelf.kt" and extract(x["use"]) == "progress"
                  and "fun progress(" in extract(x["target"]) for x in links),
          "source links resolve Kotlin aliases and Dart calls to original declarations")
    with tempfile.TemporaryDirectory() as tmp:
        stale = Path(tmp) / "stale"
        shutil.copytree(out, stale)
        (stale / "Shelf.kt").write_text("// stale Kotlin source\n")
        invoke(sys.executable, ROOT / "tool/kernel_sdk.py", "--sdk", Path(DART).resolve().parents[1], stale,
               error=["Wrong Kotlin source in component for Shelf.kt"])
        check((stale / "app.dill").exists(), "binary reader rejects stale Kotlin input")
    info = json.loads(invoke(ROOT / "kdart", "kernel", "inspect", out / "module.dill", "--offline",
                             "--library", "package:shelf/kotlin.g.dart", "--member", "progress", "--tree"))
    check(info[0]["format"] == 141 and "ConditionalExpression" in json.dumps(info),
          "Kotlin reader exposes the function body without a host or app entry")
    last = digest(out)
    cases = [
        ("Shelf.kt", "findBook(id) ?: return", 'findBook("bad") ?: return',
         ["Shelf.kt:", "ARGUMENT_TYPE_MISMATCH"]),
        ("catalog.dart", "kt.progress(book.read)", "kt.progress(book.title)",
         ["catalog.dart:", "can't be assigned"]),
        ("Shelf.kt", "fun progress", "fun unsupported() = object {}\nfun progress",
         ["Shelf.kt:", "Kernel backend"]),
        ("Shelf.kt", "fun progress", "fun notMapped() = print(35)\nfun progress",
         ["Shelf.kt:", "print without newline"]),
    ]
    with tempfile.TemporaryDirectory() as tmp:
        for i, (file, old, new, error) in enumerate(cases):
            fixture = Path(tmp) / str(i)
            shutil.copytree(SAMPLE, fixture)
            path = fixture / file
            path.write_text(path.read_text().replace(old, new, 1))
            cli("check", fixture, "--backend=ir", error=error)
            check(digest(out) == last, f"{error[-1]} stops publication and preserves the last good build")


def nominal_cycle():
    """The cyclic callback receives and returns a type owned by its Dart caller."""
    with tempfile.TemporaryDirectory() as tmp:
        fixture = Path(tmp) / "nominal"
        shutil.copytree(SAMPLE, fixture)
        config = json.loads((fixture / "kdart.json").read_text())
        config["name"] = "nominal"
        (fixture / "kdart.json").write_text(json.dumps(config))
        catalog = fixture / "catalog.dart"
        catalog.write_text(catalog.read_text().replace("kt.progress(book.read)", "kt.progress(kt.advance(book, 0).read)"))
        # A Dart unit also constructs a Kotlin class while Kotlin imports
        # top-level functions and the Book class from that same Dart unit.
        with (fixture / "Shelf.kt").open("a") as kotlin:
            kotlin.write('\nclass Caption(val title: String) { fun decorate() = "[$title]" }\n')
        with catalog.open("a") as dart:
            dart.write("\nString decorate() => kt.Caption('abc').decorate();\n")
        entry = fixture / "main.dart"
        entry.write_text(entry.read_text().replace(
            "void main() {", "void main() {\n  if (decorate() != '[abc]') throw StateError('bad Kotlin class');"
        ))
        paired(fixture, "nominal", "same object: true", kotlin_main=False)
        catalog.write_text(catalog.read_text().replace("kt.advance(book, 0).read", "kt.advance(1, 0)"))
        cli("check", fixture, "--backend", "kernel", error=["catalog.dart:", "advance", "Book"])
        check(True, "a forward reference is checked against the actual declaring library")


def classes():
    with tempfile.TemporaryDirectory() as tmp:
        project = Path(tmp)
        config = {"name": "kernel_class_check", "backend": "ir", "sdk": True,
                  "kotlin": ["Main.kt", "Child.kt"], "libraries": []}
        (project / "kdart.json").write_text(json.dumps(config))
        # A short second file after a longer ABI declaration exposes stale
        # constructor and default-value offsets during dart2js inlining.
        (project / "Child.kt").write_text(
            "class Child(val key: Int = 42) : Base(key) { val next = key + 1 }\n"
        )
        main = project / "Main.kt"
        main.write_text("""
            import kdart.*
            open class Base(val id: Int)
            var evaluations = 0
            class Counter(var value: Int) {
                private val increment = 2
                suspend fun read(): Int = completed(value).await()
                fun next(): Int {
                    value += increment
                    return value
                }
            }
            fun same(counter: Counter): Counter {
                evaluations++
                return counter
            }
            suspend fun main() {
                val child = Child()
                println("${child.id} -> ${child.next}")
                val c = Counter(40)
                val handle = same(c)::value
                val prior = same(c).value++
                println("$prior -> ${handle.get()} -> ${c.next()}")
                handle.set(42)
                println("${c.read()} / $evaluations")
            }
        """, encoding="utf-8")
        paired(project, config["name"], "42 -> 43\n40 -> 41 -> 43\n42 / 2", kotlin_main=True)
        main.write_text("open class Base(val id: Int)\nfun main() = 1")
        cli("check", project, error=["main() returning Unit"])


if __name__ == "__main__":
    paired(ROOT / "examples/kernel", "page_turns", "海风来信 · 正文 · 第 12 页\n翻页 6 次\n未命名", kotlin_main=True)
    paired(ROOT / "examples/kernel-sdk", "geometry", "distance=5, longest=4, sqrt=9, pi=true", kotlin_main=True)
    binary_inputs()
    generic_output()
    classes()
    mixed()
    nominal_cycle()
