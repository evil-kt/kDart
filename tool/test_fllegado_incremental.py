"""Check FlLegado invalidation boundaries using only temporary copies of application sources."""
import argparse
import json
import sys
from pathlib import Path
import subprocess
import tempfile

from benchmark_incremental import ROOT, command, copy_host, run, sha, summary, verify
from test import check


def published(folder):
    return {p.relative_to(folder): sha(p) for p in folder.rglob("*") if p.is_file()}


def flutter(project):
    folder = project / "build/kdart-kernel/flutter"
    run(project, "check", True, True)
    initial = verify(project, "check")
    web_device = project / "kotlin/WebDevice.kt"
    original = web_device.read_text(encoding="utf-8")
    updated = original.replace('get() = "web"', 'get() = "browser"')
    check(updated != original, "the conditional Web implementation can be edited in isolation")
    web_device.write_text(updated, encoding="utf-8")
    _, stats = run(project, "check", True, True)
    result = verify(project, "check")
    check(stats["emittedBodies"] == 0 and result["kernel.json"] != initial["kernel.json"]
          and result["app.dill"] == initial["app.dill"] and result["module.dill"] == initial["module.dill"],
          "a Web-only edit updates the shared IR and leaves native Kernel unchanged")
    web_device.write_text(original, encoding="utf-8")
    run(project, "check", True, True)
    check(verify(project, "check") == initial, "undo restores all products")

    test = project / "test/widget_test.dart"
    source = test.read_text(encoding="utf-8")
    marker = "void main() {"
    assert source.count(marker) == 1
    test.write_text(source.replace(marker, marker + """
  test('reject cached execution', () => fail('INTENTIONAL_RECHECK'));
"""), encoding="utf-8")
    before = published(folder)
    failed = subprocess.run(command(project, "test", True, True), cwd=ROOT,
                            capture_output=True, text=True, encoding="utf-8")
    check(failed.returncode != 0 and "INTENTIONAL_RECHECK" in failed.stdout and "-1:" in failed.stdout,
          "a test-only edit is executed on the cached application")
    check(before == published(folder), "a test failure preserves the last good products and cache")
    test.write_text(source, encoding="utf-8")
    _, stats = run(project, "test", True, True)
    check(stats["status"] == "retest" and verify(project, "test") == initial,
          "after recovery all 57 tests run on the verified component")
    _, stats = run(project, "check", True, True)
    check(stats["status"] == "up-to-date" and stats["packagesHit"], "check after test reuses locked packages")


def source_map(project):
    sys.path.insert(0, str(ROOT))
    from tool.kernel_backend import repair_source_map
    # The same SDK dependency has an absolute name in a detached checkout
    # and a relative name when the directory shares a parent with the SDK.
    sample = project.parent / "map"
    work = sample / "program"
    build = work / ".dart_tool/flutter_build/revision"
    build.mkdir(parents=True)
    (build / "app.dill").touch()
    path = sample / "main.dart.js.map"
    path.write_text(json.dumps({"sources": ["../../../../tools/lib/value.dart", "../../../lib/kstate.dart",
                                                   "org-dartlang-kdart:/FlLegado/App.kt"], "mappings": "AAAA"}))
    repair_source_map(sample, ["App.kt"], path.name, web_root=work)
    data = json.loads(path.read_bytes())
    expected = (sample / "tools/lib/value.dart").as_uri().removeprefix("file://")
    check(data["sources"] == [expected, "../../../lib/kstate.dart", "App.kt"] and data["mappings"] == "AAAA",
          "external Web sources resolve from the original compiler directory without shifting offsets")


def web(project):
    folder = project / "build/kdart-kernel/web"
    run(project, "build", True, True)
    initial = verify(project, "build")
    asset = project / "web/index.html"
    source = asset.read_text(encoding="utf-8")
    asset.write_text(source + "\n<!-- ASSET_RECHECK -->\n", encoding="utf-8")
    _, stats = run(project, "build", True, True)
    check(stats["status"] != "up-to-date" and stats["checkedCount"] == 0 and stats["emittedBodies"] == 0,
          "a static Web asset refreshes packaging without generating new Kotlin bodies")
    check(verify(project, "build") == initial and "ASSET_RECHECK" in (folder / "web/index.html").read_text(),
          "the updated index is published with unchanged JS, source map and IR")

    result = subprocess.run([*command(project, "build", True, True), "--base-href", "/reader/"],
                            cwd=ROOT, capture_output=True, text=True, encoding="utf-8")
    if result.returncode:
        raise RuntimeError((result.stdout + result.stderr)[-2000:])
    check(summary(result.stdout)["emittedBodies"] == 0 and
          '<base href="/reader/">' in (folder / "web/index.html").read_text(),
          "changing only the base href invalidates the bundle")


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("project", nargs="?", type=Path, default=ROOT.parent / "FlLegado")
    cli.add_argument("--web", action="store_true", help="also check Web assets and base URL")
    args = cli.parse_args()
    with tempfile.TemporaryDirectory(prefix="kdart-host-incremental-") as tmp:
        host = Path(tmp).resolve() / "FlLegado"
        copy_host(args.project, host)
        flutter(host)
        if args.web:
            source_map(host)
            web(host)
