"""Compare real edit requests on FlLegado against independently compiled reference outputs."""
import argparse
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import platform
import statistics
import subprocess
import tempfile

from benchmark_incremental import ROOT, RULE, EDIT, SIGNATURE, compare, copy_host, run, session, sha, verify


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("project", nargs="?", type=Path, default=ROOT.parent / "FlLegado")
    cli.add_argument("--rounds", type=int, default=6)
    cli.add_argument("--offline", action="store_true")
    cli.add_argument("--output", type=Path)
    args = cli.parse_args()
    if args.rounds < 1:
        cli.error("at least one round is required")
    if os.environ.get("KDART_VERIFY_SDK") == "1":
        cli.error("delta requires the Kotlin reader. Run benchmark_incremental.py for mandatory SDK verification.")
    project = args.project.resolve()
    # Vary both contents and token lengths. No value from this series is used to warm up the worker.
    edits = {str(n): RULE.replace("take(5)", f"take({n})") for n in (7, 12, 23, 104, 25, 8, 127, 11)}
    rules = {"base": RULE, "body": EDIT, "signature": SIGNATURE, **edits}
    samples, hashes = [], {}

    def save(complete=False):
        medians = {}
        for case in sorted({r["case"] for r in samples}):
            times = [r["wall"] for r in samples if r["case"] == case]
            medians[case] = dict(n=len(times), median=round(statistics.median(times), 6), min=min(times), max=max(times))
        report = dict(complete=complete, application="FlLegado", time=datetime.now(timezone.utc).isoformat(),
                      system=platform.system(), architecture=platform.machine(), units="seconds",
                      offline=args.offline, rounds=args.rounds, medians=medians, rules=rules, hashes=hashes, samples=samples)
        if args.output:
            args.output.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        if complete:
            print(json.dumps(medians, indent=2))

    def record(case, key, wall, stats):
        samples.append(dict(case=case, input=key, wall=wall, **stats))
        print(f"{case:22} {key:10} {wall:7.3f} s  {stats['status']}  emitted {stats['emittedBodies']}", flush=True)
        save()

    # Compile the compiler once. The per-command launcher checks remain inside CLI timings.
    subprocess.run([ROOT / ("gradlew.bat" if os.name == "nt" else "gradlew"), "-q", "--max-workers=2",
                    "installDist", *(["--offline"] if args.offline else [])], cwd=ROOT, check=True)
    with tempfile.TemporaryDirectory(prefix="fllegado-session-") as temp:
        root = Path(temp).resolve()
        ref = root / "full"
        set_ref = copy_host(project, ref)
        for key, body in rules.items():
            set_ref(body)
            wall, stats = run(ref, "check", False, args.offline)
            hashes[key] = verify(ref, "check")
            record("full", key, wall, stats)
        # Give each mode its own JVM and exactly two warm-up edits.
        for mode in ("check", "delta"):
            active = root / mode
            change = copy_host(project, active)
            with session(active, args.offline) as request:
                current = published = "base"
                public = active / "build/kdart-kernel/flutter"
                initial = request(first=True)
                compare("start", hashes["base"], verify(active, "check"))
                record(mode + "-start", current, *initial)

                def edit(action, key, case):
                    nonlocal current, published
                    change(rules[key])
                    wall, stats = request(action=action)
                    if action == "delta" and key != current:
                        if stats["status"] != "delta" or stats["baseModule"] != hashes[current]["module.dill"]:
                            raise ValueError("Incorrect or stale delta base")
                        module, delta = Path(stats.pop("module")), Path(stats.pop("delta"))
                        if stats["moduleHash"] != hashes[key]["module.dill"] or stats["deltaHash"] != sha(delta):
                            raise ValueError("Incorrect module or delta digest")
                        for filename in ("module.dill", "kernel.json", "fir.json"):
                            if sha(module.parent / filename) != hashes[key][filename]:
                                raise ValueError(f"Delta differs from full build for {key} in {filename}")
                        if sha(public / "app.dill") != hashes[published]["app.dill"]:
                            raise ValueError("Delta overwrote published app")
                        stats["deltaBytes"] = delta.stat().st_size
                    elif action == "check":
                        compare(case, hashes[key], verify(active, "check"))
                        published = key
                    elif stats["status"] != "up-to-date":
                        raise ValueError("Unchanged input was recompiled")
                    current = key
                    record(case, key, wall, stats)

                for key in ("body", "base"):
                    edit(mode, key, mode + "-warmup")
                for _ in range(args.rounds):
                    for key, tag in (("base", "unchanged"), ("body", "body"), ("signature", "signature"), ("base", "undo")):
                        edit(mode, key, mode + "-" + tag)
                for key in edits:
                    edit(mode, key, mode + "-distinct")
                if mode == "delta":
                    edit("check", current, "promote")
                    if samples[-1]["status"] != "promote" or samples[-1]["emittedBodies"] != 0:
                        raise ValueError("Publishing a validated overlay performed another compilation")
                    edit("check", "base", "reset")
        for _ in range(3):
            for key in ("body", "base"):
                change(rules[key])
                result = run(active, "check", True, args.offline)
                compare("CLI", hashes[key], verify(active, "check"))
                record("cli-body", key, *result)
    save(complete=True)


if __name__ == "__main__":
    main()
