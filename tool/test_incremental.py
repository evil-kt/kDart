"""End-to-end incremental regression tests. Creates only disposable projects and build outputs."""
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile

from test import DART, ROOT, SAMPLE, check, digest, invoke

PRODUCTS = ("kernel.json", "module.dill", "app.dill", "fir.json", "verified.json", "links.json")


def status(text):
    return json.loads(next(line.removeprefix("KDART_STATS ") for line in text.splitlines()
                           if line.startswith("KDART_STATS ")))


def command(project, mode="check"):
    return [sys.executable, ROOT / "kdart", mode, project, "--backend", "kernel", "--timings", "--offline"]


def compile_once(project, *, incremental=True, mode="check", error=None, target="vm"):
    return invoke(*command(project, mode), "--target", target,
                  "--incremental" if incremental else "--no-incremental", error=error)


def artifacts(folder):
    return {f: (folder / f).read_bytes() for f in PRODUCTS}


def compare_fresh(project, folder):
    before = artifacts(folder)
    compile_once(project, incremental=False)
    after = artifacts(folder)
    check(before == after, "full and incremental outputs agree: " + ", ".join(PRODUCTS))
    check(not (folder / ".kdart-cache").exists(), "forced full compilation uses no old state")


def write_config(project, name, sources, **options):
    project.mkdir(exist_ok=True)
    data = dict(name=name, kotlin=sources, libraries=[], backend="kernel", **options)
    (project / "kdart.json").write_text(json.dumps(data), encoding="utf-8")


def session(project, folder):
    source = project / "Rules.kt"
    client = project / "Main.kt"
    original = source.read_text(encoding="utf-8")
    with tempfile.TemporaryFile("w+", encoding="utf-8") as err:
        worker = subprocess.Popen([*command(project), "--session"], cwd=ROOT, stdin=subprocess.PIPE,
                                  stdout=subprocess.PIPE, stderr=err, text=True, encoding="utf-8")

        def step(*, first=False, fail=False):
            if not first:
                worker.stdin.write("check\n")
                worker.stdin.flush()
            output = []
            for line in worker.stdout:
                if line.startswith("KDART_SESSION "):
                    if (line.strip() == "KDART_SESSION ok") != fail:
                        return None if fail else status("".join(output))
                    break
                output.append(line)
            err.seek(0)
            raise RuntimeError("".join(output) + err.read())

        try:
            cold = step(first=True)
            check(cold["status"] == "cold" and cold["reusedBodies"] == 0, "empty cache")
            stamp = (folder / "app.dill").stat().st_mtime_ns
            initial = artifacts(folder)
            check(step()["status"] == "up-to-date" and stamp == (folder / "app.dill").stat().st_mtime_ns,
                  "no change does not republish")
            before = source.stat()
            source.write_text(original.replace("x + 1", "x + 2"))
            os.utime(source, ns=(before.st_atime_ns, before.st_mtime_ns))
            changed = step()
            check(changed["checked"] == ["Rules.kt"] and changed["emittedBodies"] == 1 and
                  changed["reusedBodies"] > 0, "same-length content change is found even at identical mtime")
            check("blue 44" in invoke(DART, folder / "app.dill"), "the edited body actually runs")
            source.write_text(original.replace("x + 1", 'x + "📖".length'), encoding="utf-8")
            moved = step()
            check(moved["relocatedBodies"] > 0 and moved["emittedBodies"] == 1
                  and "blue 44" in invoke(DART, folder / "app.dill"),
                  "supplementary characters shift later source locations in UTF-16 units")
            last = digest(folder)
            source.write_text(original.replace("x + 1", "x + missing"))
            step(fail=True)
            check(last == digest(folder), "an invalid Kotlin edit preserves all published outputs and cache entries")
            source.write_text(original)
            step()
            check(initial == artifacts(folder), "undo after a failed edit restores all original bytes")
            source.write_text(original.replace("x: Int) = x + 1", "x: Int, by: Int = 3) = x + by"))
            abi = step()
            check(set(abi["checked"]) == {"Main.kt","Rules.kt"} and "Main.kt" in abi["affected"]
                  and abi["signatureChanges"] > 0 and abi["relocatedBodies"] > 0,
                  "signature change checks caller and adjusts later offsets")
            check("blue 45" in invoke(DART, folder / "app.dill"), "updated default arguments reach callers")
            client.write_text(client.read_text().replace("step(42)", "step(43)"))
            step()
            check("blue 46" in invoke(DART, folder / "app.dill"), "multiple edits inside one session")
        finally:
            if worker.poll() is None:
                worker.stdin.write("quit\n")
                worker.stdin.flush()
                try:
                    worker.wait(timeout=30)
                except subprocess.TimeoutExpired:
                    worker.kill()
                    worker.wait()
            worker.stdin.close()
            worker.stdout.close()
    compare_fresh(project, folder)


def corruption(project, folder):
    compile_once(project)
    clean = artifacts(folder)
    for name in ("module.dill", ".kdart-cache/frontend.json", ".kdart-cache/manifest.json"):
        (folder / name).write_bytes(b"bad cache")
        stats = status(compile_once(project))
        check(stats["status"] == "invalid-cache" and clean == artifacts(folder), "repairs damaged " + name)
    (project / "Extra.kt").write_text("fun extra() = 1")
    config = json.loads((project / "kdart.json").read_text())
    config["kotlin"].append("Extra.kt")
    (project / "kdart.json").write_text(json.dumps(config))
    check(status(compile_once(project))["status"] == "environment", "adding a source invalidates the old context")
    config["kotlin"].remove("Extra.kt")
    (project / "kdart.json").write_text(json.dumps(config))
    (project / "Extra.kt").unlink()
    compile_once(project)
    check(not (folder / "Extra.kt").exists() and clean == artifacts(folder), "removed source and its symbols disappear")


def executions(project):
    for target in ("vm", "js"):
        if target == "js":
            compile_once(project, target=target)
        tested = compile_once(project, mode="test", target=target)
        check("blue 46" in tested and status(tested)["status"] == "retest",
              f"{target} test loads cached IR and still executes the test")
        run = compile_once(project, mode="run", target=target)
        check("blue 46" in run and status(run)["status"] == "reuse-component",
              f"{target} run always launches the program, including on a cache hit")


def binary(root, name, producer, folder):
    client = root / "client"
    destination = folder.parent.parent / (name + "_client") / "vm"
    write_config(client, name + "_client", ["Main.kt"], kernelLibraries={
        "rules":{"path":str(folder/"module.dill"), "uri":f"package:{name}/kotlin.g.dart", "show":["step"]}})
    (client / "Main.kt").write_text("import dart.rules.step\nfun main() = println(step(1L))")
    compile_once(client)
    check(invoke(DART, destination/"app.dill").strip() == "4", "module dependency before the edit")
    source = producer / "Rules.kt"
    source.write_text(source.read_text().replace("x + by", "x + by + 1"))
    compile_once(producer)
    result = compile_once(client)
    check(status(result)["status"] == "environment" and invoke(DART, destination/"app.dill").strip() == "5",
          "replaced binary at the same path invalidates dependency bindings and output")


def mixed(root, name, build):
    project = root / "shelf"
    shutil.copytree(SAMPLE, project)
    config = json.loads((project/"kdart.json").read_bytes())
    config["name"] = name
    (project/"kdart.json").write_text(json.dumps(config))
    folder = build / name / "vm"
    compile_once(project)
    kotlin = project/"Shelf.kt"
    kotlin.write_text(kotlin.read_text().replace("未找到","找不到"))
    data = status(compile_once(project))
    check(data["analyzerHit"] and not data["hostHit"] and data["status"] == "relink",
          "cyclic Dart caller is rechecked against current Kotlin signatures")
    dart = project/"catalog.dart"
    dart.write_text(dart.read_text()+"\n// edited Dart dependency\n")
    change = status(compile_once(project))
    check(not change["analyzerHit"] and change["status"] == "environment", "Dart changes invalidate Analyzer facts")
    compare_fresh(project,folder)


def main():
    build = ROOT / "build/kernel"
    with tempfile.TemporaryDirectory(prefix="inc_") as temp:
        root = Path(temp).resolve()
        name = root.name.replace("-", "_")
        producer = root / "producer"
        folder = build / name / "vm"
        outputs = [build / (name + suffix) for suffix in ("","_client","_mixed")]
        assert not any(d.exists() for d in outputs)
        try:
            write_config(producer, name, ["Main.kt", "Rules.kt", "Ink.kt"])
            (producer/"Rules.kt").write_text("fun step(x: Int) = x + 1\nfun tone() = Ink.blue\nfun other() = 3\n")
            (producer/"Ink.kt").write_text("enum class Ink { blue, red }\n")
            (producer/"Main.kt").write_text('fun main() { println("${tone().name} ${step(42)}") }\n')
            session(producer,folder)
            corruption(producer,folder)
            executions(producer)
            binary(root,name,producer,folder)
            mixed(root,name + "_mixed",build)
        finally:
            for out in outputs:
                if out.is_dir():
                    shutil.rmtree(out)


if __name__ == "__main__":
    main()
