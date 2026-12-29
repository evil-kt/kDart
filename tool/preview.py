"""Foreground save → Kernel → Dart VM → Flutter reassemble loop for kFlutter."""
from concurrent.futures import ThreadPoolExecutor
import contextlib
from http.client import HTTPException
import json
import os
from pathlib import Path
import re
import select
import signal
import subprocess
import sys
import time

from .incremental import digest
from .kernel_sdk import ROOT
from .preview_macos import bundle, executable, native_inputs
from .preview_vm import Window


class CompileError(Exception):
    pass


class Compiler:
    """Keep the existing --session transaction protocol as the compiler boundary."""
    def __init__(self, project, offline):
        command = [sys.executable, ROOT / "kdart", "flutter", "check", project, "--backend", "kernel",
                   "--session", "--timings", *(["--offline"] if offline else [])]
        self.proc = subprocess.Popen(command, cwd=ROOT, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                     stderr=subprocess.STDOUT, encoding="utf-8", errors="replace",
                                     start_new_session=True)

    def request(self, action=None):
        if action:
            self.proc.stdin.write(action + "\n")
            self.proc.stdin.flush()
        report = None
        messages = []
        for line in self.proc.stdout:
            if line.startswith("KDART_STATS "):
                report = json.loads(line[12:])
            elif line.startswith("KDART_SESSION "):
                if line.strip() == "KDART_SESSION ok" and report:
                    return report
                raise CompileError("".join(messages[-16:]).strip() or "Kotlin compilation failed")
            elif not line.startswith(("KDART_DELTA ", "Kernel ", "Incremental ")):
                messages.append(line)
        raise RuntimeError("Compiler stopped. " + "".join(messages[-16:]).strip())

    def close(self):
        with contextlib.suppress(BrokenPipeError):
            self.proc.stdin.close()
        try:
            self.proc.wait(timeout=6)
        except subprocess.TimeoutExpired:
            with contextlib.suppress(ProcessLookupError):
                os.killpg(self.proc.pid, signal.SIGTERM)
            self.proc.wait(timeout=5)
        self.proc.stdout.close()


def source_state(project):
    """Watch declared source locations, not compiler output, editor backups or touch times."""
    code, resources = {}, {}
    for folder in (project, project / "kotlin"):
        for path in folder.glob("*.kt"):
            if re.fullmatch(r"[A-Za-z][A-Za-z0-9_]*\.kt", path.name):
                code[str(path.relative_to(project))] = digest(path)
    for name in ("kdart.json", "surface.json", "pubspec.yaml", "pubspec.lock"):
        path = project / name
        if path.is_file():
            resources[name] = digest(path)
    # Only native inputs declared by this project affect its preview host.
    try:
        config = json.loads((project / "kdart.json").read_bytes())
        swift, icon = native_inputs(project, config)
        for path in [*swift, *([icon] if icon else [])]:
            resources[str(path.relative_to(project))] = digest(path)
    except (OSError, ValueError, AttributeError, TypeError):
        # Partial editor saves still need to trigger a diagnostic after debounce.
        resources["native"] = None
    for folder, pattern in (("lib", "*.dart"), ("assets", "*"), ("fonts", "*")):
        for path in (project / folder).rglob(pattern):
            if not path.is_file() or path.name.startswith("."):
                continue
            info = path.stat()
            resources[str(path.relative_to(project))] = (info.st_ino, info.st_size, info.st_ctime_ns, info.st_mtime_ns)
    for path in project.glob("*.dart"):
        if path.is_file():
            resources[path.name] = digest(path)
    return code, resources


class SaveEvents:
    """Watch both files (in-place writes) and directories (atomic replacements)."""
    def __init__(self, project):
        self.project = project
        self.queue = None
        self.descriptors = []
        self.next_scan = time.monotonic() + 1
        self.arm()

    def arm(self):
        self.close()
        try:
            self.queue = select.kqueue()
            flags = (select.KQ_NOTE_WRITE | select.KQ_NOTE_EXTEND | select.KQ_NOTE_ATTRIB |
                     select.KQ_NOTE_RENAME | select.KQ_NOTE_DELETE)
            changes = []
            for directory in (self.project, self.project / "kotlin"):
                if not directory.is_dir():
                    continue
                for path in (directory, *directory.glob("*.kt"), *directory.glob("*.json")):
                    try:
                        fd = os.open(path, os.O_EVTONLY)
                    except FileNotFoundError:
                        continue
                    self.descriptors.append(fd)
                    changes.append(select.kevent(fd, filter=select.KQ_FILTER_VNODE,
                                                flags=select.KQ_EV_ADD | select.KQ_EV_CLEAR, fflags=flags))
            self.queue.control(changes, 0, 0)
        except (OSError, AttributeError):
            # A sandbox, a remote filesystem or a file descriptor limit may
            # preclude vnode notifications. Content checks remain authoritative.
            self.close()

    def wait(self, timeout):
        if self.queue is None:
            time.sleep(min(0.12, timeout))
            return True
        if self.queue.control([], 1, timeout):
            self.arm()
            return True
        if time.monotonic() >= self.next_scan:
            self.next_scan = time.monotonic() + 1
            return True
        return False

    def close(self):
        if self.queue:
            self.queue.close()
            self.queue = None
        for fd in self.descriptors:
            os.close(fd)
        self.descriptors.clear()


def prepare_project(project, base):
    config = json.loads((project / "kdart.json").read_text(encoding="utf-8"))
    if not isinstance(config, dict) or not config.get("flutter"):
        raise ValueError("Preview requires a kFlutter project")
    if config.get("layout") == "flutter":
        if not isinstance(config.get("units"), dict) or "main" not in config["units"]:
            raise ValueError("Live preview needs a Kotlin main() in units.main")
        return project, config
    # Standalone kFlutter examples normally use a Dart launcher around App().
    # Give them a Kotlin entry in a private host so the compiler can emit deltas.
    if (project / config.get("entry", "main.dart")).exists():
        raise ValueError("Preview requires a Kotlin entry or a standalone App() example")
    files = config["kotlin"]
    libraries = config.get("libraries", ["kflutter.dart"])
    for names, suffix in ((files, "kt"), (libraries, "dart")):
        if not all(re.fullmatch(r"[A-Za-z][A-Za-z0-9_]*[.]" + suffix, name) for name in names):
            raise ValueError("Invalid example source name")
    packages = []
    for name in files:
        text = (project / name).read_text(encoding="utf-8")
        if re.search(r"(?m)^\s*(?:public\s+)?fun\s+App\s*\(\s*\)", text):
            match = re.search(r"(?m)^\s*package\s+([\w.]+)", text)
            packages.append("package " + match[1] + "\n" if match else "")
    launcher = "KFlutterPreviewMain.kt"
    if len(packages) != 1 or launcher in files:
        raise ValueError("Expected one Kotlin App() function for the standalone preview")
    host = base / "example"
    src = host / "kotlin"
    src.mkdir(parents=True, exist_ok=True)
    lib = host / "lib"
    lib.mkdir(exist_ok=True)
    links = {src / name: project / name for name in files}
    links.update({lib / name: project / name for name in set(libraries) - {"kflutter.dart", "kstate.dart"}})
    for name in ("pubspec.yaml", "pubspec.lock", "surface.json", "assets", "fonts"):
        links[host / name] = project / name
    for path in [*src.iterdir(), *lib.iterdir(), *host.iterdir()]:
        if path.is_symlink() and (path not in links or path.readlink() != links[path]):
            path.unlink()
    for path, target in links.items():
        if not path.is_symlink():
            path.symlink_to(target)
    (src / launcher).write_text(packages[0] + """
import pub.flutter.widgets.WidgetsFlutterBinding
import pub.flutter.widgets.runApp

fun main() {
    WidgetsFlutterBinding.ensureInitialized()
    runApp(App())
}
""", encoding="utf-8")
    config.update(layout="flutter", sdk=True, kotlin=[*files, launcher],
                  units={**config.get("units", {}), "main": [launcher]})
    (host / "kdart.json").write_text(json.dumps(config), encoding="utf-8")
    return host, config


class Preview:
    def __init__(self, project, offline, timings):
        self.project = project
        self.base = project / "build/kdart-preview/macos"
        self.sdk = Path(os.environ["FLUTTER_ROOT"])
        self.offline = offline
        self.timings = timings
        self.compiler = self.window = self.resources = None
        self.restart_needed = False

    def notify(self, event, **details):
        if self.timings:
            print("KFLUTTER_PREVIEW " + json.dumps(dict(event=event, **details), ensure_ascii=False), flush=True)

    embedded = False

    def launch(self):
        sources, icon = native_inputs(self.project, self.config)
        binary = executable(self.base, self.sdk, sources)
        output = self.host / "build/kdart-kernel/flutter"
        new = Window(*bundle(self.base, self.sdk, self.host, self.config, output, binary, icon, self.offline))
        try:
            new.start(embedded=self.embedded)
        except BaseException:
            new.close()
            raise
        if self.window:
            self.window.close()
        self.window = new

    def update(self, state, command):
        start = time.perf_counter()
        if self.window:
            self.window.status("busy", "编译中…")
        changed = state[1] != self.resources
        new_project = changed and (not self.resources or state[1].get("kdart.json") != self.resources.get("kdart.json"))
        self.restart_needed |= changed or command == "restart"
        if new_project or self.compiler is None or self.compiler.proc.poll() is not None:
            self.host, self.config = prepare_project(self.project, self.base)
            if self.compiler:
                self.compiler.close()
            self.compiler = Compiler(self.host, self.offline)
            self.restart_needed = True
            self.resources = state[1]
            print("Opening Kotlin/Kernel session…", flush=True)
            # Warm the Swift module cache alongside K2 on a first launch.
            with ThreadPoolExecutor(max_workers=1) as pool:
                sources, _ = native_inputs(self.project, self.config)
                host_build = pool.submit(executable, self.base, self.sdk, sources)
                stats = self.compiler.request()
                host_build.result()
        else:
            if self.host != self.project:
                # A package rename can also change the generated Kotlin entry.
                self.host, self.config = prepare_project(self.project, self.base)
            stats = self.compiler.request("check" if self.restart_needed else "delta")
        self.resources = state[1]
        compiled = time.perf_counter()
        if self.window and not self.window.running:
            return
        restart = self.restart_needed or "deltaFallback" in stats or stats["status"] not in ("delta", "up-to-date")
        if not restart:
            try:
                self.window.apply(stats)
            except (HTTPException, OSError, ValueError, RuntimeError, KeyError) as error:
                # The VM can reject a shape change. Never apply a later delta
                # to a VM whose last accepted module is now uncertain.
                self.restart_needed = restart = True
                print(f"Hot reload failed ({error}). Restarting from a full check.", flush=True)
                stats = self.compiler.request("check")
        if restart:
            self.restart_needed = True
            event = "restart" if self.window else "ready"
            self.launch()
            self.restart_needed = False
        else:
            event = "reload" if stats["status"] == "delta" else "unchanged"
        end = time.perf_counter()
        ms = round((end - start) * 1000)
        elapsed = round((compiled - start) * 1000)
        label = {"ready": "已连接", "reload": f"已更新 · {ms} ms", "unchanged": "已同步", "restart": "已重启"}[event]
        self.window.status("live", label, "正在监听 Kotlin 文件 · 保存后自动热重载")
        print(f"{event} · {self.project.name} · {ms} ms (compile {elapsed} ms)", flush=True)
        self.notify(event, compileMs=elapsed, totalMs=ms, pid=self.window.proc.pid,
                    isolate=self.window.service.isolate, emitted=stats["emittedBodies"],
                    reused=stats.get("reusedBodies", 0), reusedFir=stats.get("reusedFir", 0),
                    libraries=stats.get("deltaLibraries", []))

    def next_command(self):
        return self.window.command() if self.window else None

    def watch(self):
        previous = deadline = None
        events = SaveEvents(self.project)
        scan = True
        try:
            while self.window is None or self.window.running:
                command = self.next_command()
                if command == "stop":
                    return
                if scan or command or deadline is not None:
                    try:
                        state = source_state(self.project)
                    except FileNotFoundError:
                        # An editor can atomically replace a file during the scan.
                        time.sleep(0.05)
                        scan = True
                        continue
                    if state != previous:
                        deadline = time.monotonic() + (0.075 if previous is not None else 0)
                        previous = state
                if command or (deadline is not None and time.monotonic() >= deadline):
                    deadline = None
                    try:
                        self.update(previous, command)
                    except (CompileError, RuntimeError, OSError, ValueError, KeyError, TypeError) as error:
                        if not self.window and not isinstance(error, CompileError):
                            raise
                        if not isinstance(error, CompileError):
                            self.restart_needed = True
                        if self.window:
                            self.window.status("error", "更新失败 · 查看详情", error=str(error))
                        print(f"Preview: {error}\nWaiting for a corrected save…", file=sys.stderr, flush=True)
                        self.notify("error", message=str(error))
                timeout = 0.15 if deadline is None else max(0, deadline - time.monotonic())
                scan = events.wait(timeout)
        finally:
            events.close()
            try:
                if self.window:
                    self.window.close()
            finally:
                if self.compiler:
                    self.compiler.close()


def preview(project, offline, timings, embedded=False):
    import fcntl
    if not (project / "kdart.json").is_file():
        raise ValueError(f"Missing kdart.json in {project}")
    if embedded:
        from .preview_embedded import EmbeddedPreview
        runner = EmbeddedPreview(project, offline, True)
    else:
        runner = Preview(project, offline, timings)
    runner.base.mkdir(parents=True, exist_ok=True)
    with (runner.base / "session.lock").open("a+b") as lock:
        try:
            fcntl.flock(lock.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise RuntimeError("This project already has an open macOS preview") from None
        print(f"kFlutter Preview · {project}", flush=True)
        if not embedded:
            print("Save Kotlin to reload. Close the window or press Ctrl+C to stop.", flush=True)
        preview_signal = signal.signal(signal.SIGTERM, signal.default_int_handler)
        try:
            runner.watch()
        finally:
            signal.signal(signal.SIGTERM, preview_signal)
