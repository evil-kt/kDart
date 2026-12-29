"""Real macOS preview regression. Edits only a private copy of FlLegado."""
import argparse
import base64
import json
import os
from pathlib import Path
from queue import Queue
import shutil
import sys
import tempfile
import threading
import time

from benchmark_incremental import ROOT, copy_host
from test import check

sys.path.insert(0, str(ROOT))
from tool.preview import Preview, SaveEvents, source_state
from tool.preview_macos import native_inputs


def render(service, *words):
    deadline = time.monotonic() + 10
    while time.monotonic() < deadline:
        tree = service.call("ext.flutter.debugDumpRenderTree")["data"]
        if "RenderErrorBox" not in tree and all(word in tree for word in words):
            print("PASS rendered", ", ".join(words), flush=True)
            return
        time.sleep(0.025)
    raise AssertionError(f"Missing UI after reload: {words}")


def snapshot(service, path):
    """Request this Flutter widget only. Desktop capture permissions are unnecessary."""
    def find(node):
        if node.get("description") == "FlLegado":
            return node["valueId"]
        for child in node.get("children", ()):
            found = find(child)
            if found:
                return found
        return None

    group = "preview_test"
    try:
        time.sleep(0.3)
        root = service.call("ext.flutter.inspector.getRootWidgetSummaryTree", objectGroup=group)["result"]
        widget = find(root)
        check(widget is not None, "FlLegado widget is mounted")
        data = service.call("ext.flutter.inspector.screenshot", id=widget, width=1440, height=900,
                            maxPixelRatio=1, margin=0)["result"]
        png = base64.b64decode(data, validate=True)
        check(png.startswith(b"\x89PNG\r\n\x1a\n"), "received Flutter screenshot")
        path.write_bytes(png)
    finally:
        service.call("ext.flutter.inspector.disposeGroup", objectGroup=group)


def show_help(service):
    # Deliberately mutate state unrelated to the heading and keep the widget
    # mounted through a successful edit, a compiler diagnostic and recovery.
    lib = next(lib for lib in service.call("getIsolate")["libraries"]
               if lib["uri"] == "package:fllegado/kotlin.g.dart")
    classes = service.call("getObject", objectId=lib["id"])["classes"]
    cls = next(item for item in classes if item["name"] == "LoginData")
    login, = service.call("getInstances", objectId=cls["id"], limit=2)["instances"]
    service.call("invoke", targetId=login["id"], selector="toggleHelp", argumentIds="[]")


def exercise(project, frames):
    events = Queue()

    class Recorder(Preview):
        def notify(self, event, **details):
            super().notify(event, **details)
            events.put((event, details))

    runner = Recorder(project, True, True)
    runner.base.mkdir(parents=True)
    source = project / "kotlin/Connect.kt"
    text = source.read_text(encoding="utf-8")
    title = "登录 Legado Web"
    check(text.count('"' + title + '"') == 1, "found the login heading")
    help_text = "创建并复制新密钥"

    def edit(expression):
        # Atomic editor save. Do not talk to the compiler or the VM here.
        new = source.with_suffix(".tmp")
        new.write_text(text.replace('"' + title + '"', expression), encoding="utf-8")
        new.replace(source)

    def watch():
        try:
            runner.watch()
        except Exception as error:
            events.put(("failure", error))

    def expect(event, timeout=90):
        actual, details = events.get(timeout=timeout)
        if actual == "failure":
            raise details
        check(actual == event, f"expected {event}, got {actual}")
        return details

    thread = threading.Thread(target=watch, daemon=True)
    thread.start()
    try:
        initial = expect("ready", 240)
        vm = runner.window.service
        compiled = project / "build/kdart-kernel/flutter"
        generated_headers = sum(len(list((compiled / root).glob("*.kt"))) for root in ("sdk", "bindings"))
        unchanged = len(json.loads((project / "kdart.json").read_bytes())["kotlin"]) - 1 + generated_headers
        render(vm, title)
        if frames:
            snapshot(vm, frames / "login.png")
        show_help(vm)
        render(vm, title, help_text)
        for value, event, rendered in (('"连接本地阅读器"', "reload", "连接本地阅读器"),
                                       ("unresolvedPreviewValue", "error", "连接本地阅读器"),
                                       ('"保存后已更新"', "reload", "保存后已更新"),
                                       ('"' + title + '"', "reload", title)):
            edit(value)
            info = expect(event)
            if event == "reload":
                check(info["reusedFir"] == unchanged, "unchanged inputs remain warm, including after diagnostics")
                check(info["libraries"] == ["package:fllegado/kotlin.g.dart"] and info["reused"] > 0,
                      "only the changed library was loaded")
                check((info["pid"], info["isolate"]) == (initial["pid"], initial["isolate"]),
                      "kept the original native process and isolate")
            else:
                check("unresolvedPreviewValue" in info["message"] and "Connect.kt:" in info["message"],
                      "K2 diagnostic contains the edited source location")
            render(vm, rendered, help_text)
            if frames and rendered == "保存后已更新":
                snapshot(vm, frames / "updated.png")
        # The toolbar and keyboard shortcuts feed this same command queue.
        runner.window.commands.put("reload")
        expect("unchanged")
        render(vm, title, help_text)
        runner.window.commands.put("restart")
        restarted = expect("restart")
        check(restarted["pid"] != initial["pid"], "explicit restart replaced the application")
        render(runner.window.service, title)
        # Model a VM that has moved to a different module. The watcher must
        # publish the candidate and boot a fresh window instead of reloading.
        runner.window.module = "different-baseline"
        edit('"重新加载成功"')
        recovered = expect("restart")
        check(recovered["pid"] != restarted["pid"], "incompatible delta triggered a verified restart")
        render(runner.window.service, "重新加载成功")
        edit('"' + title + '"')
        expect("reload")
        render(runner.window.service, title)
    finally:
        if runner.window:
            runner.window.status("close", "")
        thread.join(timeout=15)
    check(not thread.is_alive() and not runner.window.running and runner.compiler.proc.poll() is not None,
          "window close stopped the watcher, engine and compiler")


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("project", type=Path, nargs="?", default=ROOT.parent / "FlLegado")
    cli.add_argument("--frames", type=Path, help="write Inspector screenshots of the test copy")
    args = cli.parse_args()
    if sys.platform != "darwin":
        cli.error("requires macOS")
    os.environ.setdefault("FLUTTER_ROOT", str(ROOT / ".tools/flutter"))
    os.environ.setdefault("PUB_CACHE", str(ROOT / ".tools/pub-cache"))
    os.environ.setdefault("FLUTTER_SUPPRESS_ANALYTICS", "true")
    os.environ.setdefault("DART_SUPPRESS_ANALYTICS", "true")
    source = args.project.resolve()
    if args.frames:
        args.frames.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="kflutter-window-") as tmp:
        project = Path(tmp).resolve() / "FlLegado"
        copy_host(source, project)
        config = json.loads((source / "kdart.json").read_bytes())
        sources, icon = native_inputs(source, config)
        for path in [*sources, *([icon] if icon else [])]:
            target = project / path.relative_to(source)
            target.parent.mkdir(exist_ok=True, parents=True)
            shutil.copyfile(path, target)
        # In-place writes can preserve both length and mtime.
        watcher = SaveEvents(project)
        try:
            before = source_state(project)
            rules = project / "kotlin/ReadingRules.kt"
            data = rules.read_bytes()
            stamp = rules.stat()
            rules.write_bytes(data.replace(b"take(5)", b"take(6)"))
            os.utime(rules, ns=(stamp.st_atime_ns, stamp.st_mtime_ns))
            check(watcher.wait(1) and source_state(project) != before, "same-mtime Kotlin save detected")
            rules.write_bytes(data)
        finally:
            watcher.close()
        exercise(project, args.frames)


if __name__ == "__main__":
    main()
