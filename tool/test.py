"""Run the complete CLI in temporary projects, including changes on each side."""
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
SAMPLE = ROOT / "examples/shelf"
DART_SDK = Path(os.environ.get("DART_SDK", ROOT / ".tools/dart-sdk"))
DART = str(DART_SDK / "bin/dart") if (DART_SDK / "bin/dart").is_file() else shutil.which("dart")


def invoke(*args, error=None):
    proc = subprocess.run(args, cwd=ROOT, capture_output=True, text=True, encoding="utf-8")
    if error is None:
        if proc.returncode:
            raise RuntimeError(proc.stdout + proc.stderr)
    elif proc.returncode == 0 or not all(text.lower() in proc.stderr.lower() for text in error):
        raise RuntimeError(f"Expected {error}, got {proc.returncode}\n{proc.stdout}\n{proc.stderr}")
    return proc.stdout


def digest(folder):
    return {file.relative_to(folder): hashlib.sha256(file.read_bytes()).hexdigest()
            for file in folder.rglob("*") if file.is_file()}


def check(condition, description):
    if not condition:
        raise RuntimeError(description)
    print("PASS", description, flush=True)


def suite():
    source_hashes = digest(SAMPLE)
    invoke(ROOT / "kdart", "build", SAMPLE, "--offline")
    out = ROOT / "build/programs/shelf"
    good = digest(out)
    facts = json.loads((out / "analyzer.json").read_text())
    verified = json.loads((out / "verified.json").read_text())
    fir = json.loads((out / "fir.json").read_text())
    java = Path(os.environ["JAVA_HOME"]) / "bin/java" if "JAVA_HOME" in os.environ else "java"
    cli = json.loads(invoke(java, "-cp", str(ROOT / "build/install/kdart/lib/*"),
                            "dev.evilkt.kmr.jvm.MainKt", out / "kmr.json"))
    check(cli == fir, "standalone KMR loads the kDart provider and resolves the same snapshot")
    klass = facts["libraries"][0]["classes"][0]
    check({f["name"]: f["writable"] for f in klass["fields"]} == {"title": False, "read": True},
          "Dart field identity and mutability")
    functions = {f["name"]: f for f in facts["libraries"][0]["functions"]}
    check(functions["lookup"]["parameters"][0]["type"]["name"] == "int"
          and functions["lookup"]["type"]["nullable"], "resolved Dart alias and nullability")
    signatures = {d["name"]: d.get("type") for d in fir["declarations"]}
    check(signatures["maybeTitle"] == "kotlin.String?" and signatures["advance"] == "dart.catalog.Book",
          "K2 inferred return types")
    kt = (out / "Shelf.kt").read_text()
    header = (out / "bindings/catalog.kt").read_text()
    check(any(kt[r["use"]["start"]:r["use"]["end"]] == "findBook"
              and r["target"]["path"] == "bindings/catalog.kt"
              and "lookup" in header[r["target"]["start"]:r["target"]["end"]]
              for r in fir["references"] if r["use"]["path"] == "Shelf.kt"), "Kotlin alias resolves to Dart lookup")
    calls = {(r["from"], r["to"], r["name"]) for r in verified["calls"]}
    check({("main.dart", "kotlin.g.dart", "summary"), ("kotlin.g.dart", "catalog.dart", "caption"),
           ("catalog.dart", "kotlin.g.dart", "progress")} <= calls, "resolved call cycle in Dart Analyzer")
    def extract(span):
        content = (out / span["path"]).read_text().encode("utf-16-le")
        return content[2 * span["start"]:2 * span["end"]].decode("utf-16-le")
    links = json.loads((out / "links.json").read_text())
    check(any(extract(link["use"]) == "findBook" and extract(link["target"]) == "lookup" for link in links)
          and any(extract(link["use"]) == "progress" and "fun progress(" in extract(link["target"]) for link in links),
          "both directions point to handwritten source")
    invoke(DART, "analyze", "--fatal-infos", out)
    jit = invoke(DART, out / "main.dart")
    native = invoke(out / "shelf")
    check(jit == native and "same object: true" in jit and "callbacks: 43 / 84" in jit,
          "Dart VM and native executable agree on identity, writeback, callbacks and nulls")
    print(jit, end="", flush=True)

    cases = [
        ("Shelf.kt", "findBook(id) ?: return", 'findBook("bad") ?: return',
         ["Shelf.kt:", "ARGUMENT_TYPE_MISMATCH"], "K2 rejects wrong Dart argument"),
        ("Shelf.kt", "book.read = book.read + amount", 'book.title = "bad"',
         ["Shelf.kt:", "VAL_REASSIGNMENT"], "K2 rejects writing a Dart final field"),
        ("catalog.dart", "kt.progress(book.read)", "kt.progress(book.title)",
         ["catalog.dart:", "argument_type_not_assignable"], "Analyzer rejects wrong Kotlin argument"),
        ("main.dart", "kt.maybeTitle(-1)", "kt.unknownTitle(-1)",
         ["main.dart:", "undefined_prefixed_name", "unknownTitle"], "Analyzer rejects missing Kotlin export"),
        ("Shelf.kt", "fun progress", "suspend fun progress",
         ["Shelf.kt:", "suspend"], "unsupported Kotlin feature is diagnosed"),
    ]
    with tempfile.TemporaryDirectory(prefix="kdart-regression-") as tmp:
        for i, (file, search, replacement, error, description) in enumerate(cases):
            fixture = Path(tmp) / str(i)
            shutil.copytree(SAMPLE, fixture)
            src = fixture / file
            text = src.read_text()
            if search not in text:
                raise RuntimeError(search)
            src.write_text(text.replace(search, replacement, 1))
            invoke(ROOT / "kdart", "check", fixture, "--offline", error=error)
            check(digest(out) == good, description + " and preserves the last good build")
    check(digest(SAMPLE) == source_hashes, "source tree unchanged")


if __name__ == "__main__":
    suite()
