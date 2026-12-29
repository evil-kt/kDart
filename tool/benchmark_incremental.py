"""Measure real FlLegado builds on disposable copies. Every timed result is checked against a fresh build."""
import argparse
from contextlib import contextmanager
import hashlib
import json
import os
from pathlib import Path
import platform
import shutil
import statistics
import subprocess
import sys
import tempfile
import time

ROOT = Path(__file__).resolve().parents[1]
RULE = "fun recentBooks(books: List<Book>) = books.take(5)"
EDIT = RULE.replace("take(5)", "take(6)")
SIGNATURE = "fun recentBooks(books: List<Book>, limit: Int = 6) = books.take(limit)"
PRODUCTS = ("kernel.json", "module.dill", "app.dill", "fir.json", "links.json", "verified.json")


def sha(file):
    h = hashlib.sha256()
    with file.open("rb") as source:
        for chunk in iter(lambda: source.read(2**20), b""):
            h.update(chunk)
    return h.hexdigest()


def copy_host(source, target):
    target.mkdir()
    for folder in ("kotlin", "web", "test", "assets", "fonts"):
        path = source / folder
        if path.is_dir():
            shutil.copytree(path, target / folder)
    for name in ("kdart.json", "pubspec.yaml", "pubspec.lock"):
        shutil.copyfile(source / name, target / name)
    original = (target / "kotlin/ReadingRules.kt").read_text(encoding="utf-8")
    if original.count(RULE) != 1:
        raise ValueError("This benchmark expects FlLegado 0.5.2's recentBooks declaration")

    def edit(rule):
        path = target / "kotlin/ReadingRules.kt"
        text = original.replace(RULE, rule)
        if text != path.read_text(encoding="utf-8"):
            path.write_text(text, encoding="utf-8")
    return edit


def command(project, mode, incremental, offline):
    result = [sys.executable, ROOT / "kdart", "flutter", mode, project, "--backend", "kernel", "--timings",
              "--incremental" if incremental else "--no-incremental"]
    if mode == "build":
        result += ["--target", "web"]
    return result + (["--offline"] if offline else [])


def summary(output):
    for line in output.splitlines():
        if line.startswith("KDART_STATS "):
            stats = json.loads(line.split(" ", 1)[1])
            stats["checkedCount"] = len(stats["checked"])
            if stats["checkedCount"] > 5:
                del stats["checked"]
            for key in ("affected", "changed", "parsed", "loweredFiles"):
                values = stats.get(key) or []
                if len(values) > 5:
                    stats[key] = "all" if key in ("affected", "changed") else len(values)
            return stats
    raise RuntimeError("No compiler statistics\n" + output[-1000:])


def run(project, mode, incremental, offline):
    cmd = command(project, mode, incremental, offline)
    start = time.perf_counter()
    result = subprocess.run(cmd, cwd=ROOT, capture_output=True, text=True, encoding="utf-8")
    wall = time.perf_counter() - start
    if result.returncode:
        raise RuntimeError((result.stdout + result.stderr)[-3000:])
    if mode == "test" and "+57: All tests passed!" not in result.stdout:
        raise RuntimeError("Expected 57 executed Flutter tests\n" + result.stdout[-1500:])
    return round(wall, 6), summary(result.stdout)


@contextmanager
def session(project, offline):
    cmd = command(project, "check", True, offline) + ["--session"]
    started = time.perf_counter()
    with tempfile.TemporaryFile(mode="w+", encoding="utf-8") as errors:
        proc = subprocess.Popen(cmd, cwd=ROOT, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=errors,
                                text=True, encoding="utf-8")

        def next_check(first=False, *, action="check"):
            begin = started if first else time.perf_counter()
            if not first:
                proc.stdin.write(action + "\n")
                proc.stdin.flush()
            lines = []
            for line in proc.stdout:
                if line.strip() == "KDART_SESSION ok":
                    return round(time.perf_counter()-begin, 6), summary("".join(lines))
                if line.startswith("KDART_SESSION "):
                    break
                lines.append(line)
            errors.seek(0)
            raise RuntimeError(("".join(lines) + errors.read())[-3000:])

        try:
            yield next_check
        finally:
            if proc.poll() is None:
                proc.stdin.write("quit\n")
                proc.stdin.flush()
                try:
                    proc.wait(timeout=30)
                except subprocess.TimeoutExpired:
                    proc.kill()
                    proc.wait()
            proc.stdin.close()
            proc.stdout.close()


def verify(project, mode):
    folder = project / "build/kdart-kernel" / ("web" if mode == "build" else "flutter")
    report = json.loads((folder / "kernel-report.json").read_bytes())
    if not (report["verified"] and report["writer"] == "kotlin" and report["direct"]
            and not report["emittedDartBodies"] and not report["emittedDartDeclarations"]):
        raise ValueError("The measurement did not use the direct Kotlin backend")
    if len(report["files"]) != 35 or report["bodies"] != (816 if mode == "build" else 812):
        raise ValueError("Unexpected FlLegado source or body count")
    if mode == "test" and report.get("testBodies") != [811] * 7:
        raise ValueError("The test runner did not load all the application code")
    for name, expected in report["sourceHashes"].items():
        if sha(project / "kotlin" / name) != expected:
            raise ValueError("Stale compilation for " + name)
    files = PRODUCTS + (("web/main.dart.js", "main.dart.js.map") if mode == "build" else ())
    return {name: sha(folder / name) for name in files}


def compare(name, reference, current):
    for file, expected in reference.items():
        if current.get(file) != expected:
            raise RuntimeError(f"{name} differs from full build in {file}: {expected} vs {current.get(file)}")


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("project", nargs="?", type=Path, default=ROOT.parent / "FlLegado")
    cli.add_argument("--rounds", type=int, default=3)
    cli.add_argument("--offline", action="store_true")
    cli.add_argument("--web", action="store_true", help="also compare release JS after a body edit")
    cli.add_argument("--tests", action="store_true", help="also time the 57 Flutter tests")
    cli.add_argument("--output", type=Path)
    args = cli.parse_args()
    if args.rounds < 1:
        cli.error("at least one measurement is required")
    project = args.project.resolve()
    records = []
    references = {}

    def record(label, result):
        wall, detail = result
        records.append(dict(case=label, wall=wall, **detail))
        if args.output:
            args.output.write_text(json.dumps(dict(complete=False,samples=records,hashes=references),indent=2)+"\n", encoding="utf-8")
        print(f"{label:<26} {wall:8.3f}s  {detail['status']}  K2 {detail['checkedCount']}"
              f"  generated {detail['emittedBodies']}  reused {detail['reusedBodies']}"
              f"  moved {detail['relocatedBodies']}", flush=True)

    # The launcher and package dependencies are prepared once; per-invocation
    # Gradle checks, pub resolution, sub-process startup and output writes are timed.
    subprocess.run([ROOT / ("gradlew.bat" if os.name == "nt" else "gradlew"),
                    "-q", "--max-workers=2", "installDist", *(["--offline"] if args.offline else [])],
                   check=True, cwd=ROOT)
    with tempfile.TemporaryDirectory(prefix="fllegado-benchmark-") as temp:
        work = Path(temp).resolve()
        fresh = work / "full"
        set_full = copy_host(project, fresh)
        for i in range(args.rounds):
            print(f"Round {i + 1}/{args.rounds}", flush=True)
            with tempfile.TemporaryDirectory(dir=work) as tmp:
                partial = Path(tmp) / "incremental"
                set_partial = copy_host(project, partial)
                for name, text in (("original", RULE), ("body", EDIT), ("signature", SIGNATURE)):
                    set_full(text)
                    set_partial(text)
                    pairs = [(fresh,False),(partial,True)]
                    if i % 2:
                        pairs.reverse()
                    checks = {}
                    for folder, enabled in pairs:
                        label = ("incremental-" if enabled else "full-") + name
                        record(label, run(folder,"check",enabled,args.offline))
                        checks[enabled] = verify(folder,"check")
                    compare(name, checks[False], checks[True])
                    compare(name, references.setdefault(name, checks[False]), checks[True])
                    if name == "original":
                        record("incremental-no-change", run(partial,"check",True,args.offline))
                        compare("no-change", references[name],verify(partial,"check"))

        active = work / "session"
        set_source = copy_host(project, active)
        with session(active,args.offline) as check:
            record("session-start",check(first=True))
            compare("session-start",references["original"],verify(active,"check"))
            for name, text in (("body",EDIT),("original",RULE)):
                set_source(text)
                record("session-warmup",check())
                compare(name,references[name],verify(active,"check"))
            for _ in range(args.rounds):
                for name,text in (("no-change",RULE),("body",EDIT),("signature",SIGNATURE),("undo",RULE)):
                    set_source(text)
                    record("session-"+name,check())
                    compare(name,references["original" if text == RULE else name],verify(active,"check"))

        if args.tests:
            set_full(RULE)
            record("full-tests",run(fresh,"test",False,args.offline))
            compare("tests", references["original"],verify(fresh,"test"))
            record("incremental-tests",run(active,"test",True,args.offline))
            compare("tests", references["original"],verify(active,"test"))
            set_source(EDIT)
            record("incremental-edited-tests",run(active,"test",True,args.offline))
            compare("tests", references["body"],verify(active,"test"))
            set_full(EDIT)
            record("full-edited-tests",run(fresh,"test",False,args.offline))
            compare("tests", references["body"],verify(fresh,"test"))

        if args.web:
            for name,text in (("original",RULE),("body",EDIT)):
                set_full(text)
                set_source(text)
                record("full-web-"+name,run(fresh,"build",False,args.offline))
                references["web-"+name] = verify(fresh,"build")
                record("incremental-web-"+name,run(active,"build",True,args.offline))
                compare("web", references["web-"+name],verify(active,"build"))
                if text == RULE:
                    record("incremental-web-no-change",run(active,"build",True,args.offline))
                    compare("web",references["web-original"],verify(active,"build"))

    medians = {}
    for label in sorted({r["case"] for r in records}):
        times = [r["wall"] for r in records if r["case"] == label]
        medians[label] = dict(n=len(times), median=round(statistics.median(times),6), min=min(times), max=max(times))
    report = dict(complete=True,application="FlLegado", system=platform.system(), architecture=platform.machine(),
                  offline=args.offline, verifySdk=os.environ.get("KDART_VERIFY_SDK")=="1",
                  rounds=args.rounds, units="seconds", medians=medians, samples=records, hashes=references)
    if args.output:
        args.output.write_text(json.dumps(report,ensure_ascii=False,indent=2)+"\n",encoding="utf-8")
    print("PASS all compared IR, executable components, K2 snapshots and navigation links match full compilation")
    print(json.dumps(medians,indent=2))


if __name__ == "__main__":
    main()
