"""Exercise the foreground Kernel protocol against an actual, paused local Dart VM."""
import argparse
from contextlib import contextmanager
import hashlib
from http.client import HTTPConnection
import json
import os
from pathlib import Path
import platform
import re
import shutil
import subprocess
import sys
from tempfile import TemporaryDirectory, TemporaryFile
import time
from urllib.parse import urlencode, urlsplit

from test import DART, ROOT, check, invoke
from test_incremental import artifacts, command, compare_fresh, status, write_config


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


@contextmanager
def session(project):
    with TemporaryFile(mode="w+", encoding="utf-8") as errors:
        client = subprocess.Popen([*command(project), "--session"], cwd=ROOT,
                                  env=dict(os.environ, KDART_VERIFY_SDK="0"), stdin=subprocess.PIPE,
                                  stdout=subprocess.PIPE, stderr=errors, text=True, encoding="utf-8")

        def request(action=None, *, error=False):
            if action:
                client.stdin.write(action + "\n")
                client.stdin.flush()
            lines = []
            for line in client.stdout:
                if line.startswith("KDART_SESSION "):
                    if line.strip() == "KDART_SESSION ok" and not error:
                        return status("".join(lines))
                    if line.strip() == "KDART_SESSION error" and error:
                        return None
                    break
                lines.append(line)
            errors.seek(0)
            raise RuntimeError(("".join(lines) + errors.read())[-2500:])

        try:
            yield request
        finally:
            if client.poll() is None:
                client.stdin.write("quit\n")
                client.stdin.flush()
                try:
                    client.wait(timeout=15)
                except subprocess.TimeoutExpired:
                    client.kill()
                    client.wait()
            client.stdin.close()
            client.stdout.close()


@contextmanager
def paused_isolate(cmd, *, expect=None):
    """Use a random loopback port with the service's default authentication token."""
    with TemporaryDirectory() as temp:
        log = Path(temp) / "vm.log"
        with log.open("wb") as stream:
            # The real reader starts by checking for saved credentials. Use a
            # disposable, empty settings directory for the lifetime of the VM.
            env = dict(os.environ, XDG_CONFIG_HOME=temp, APPDATA=temp, HOME=temp)
            vm = subprocess.Popen(cmd, stdout=stream, stderr=subprocess.STDOUT, cwd=temp, env=env)

        def rpc(method, **params):
            client = HTTPConnection("127.0.0.1", endpoint.port, timeout=15)
            try:
                if method != "getVM":
                    params["isolateId"] = isolate
                client.request("GET", endpoint.path + method + "?" + urlencode(params))
                result = json.load(client.getresponse())
                if "error" in result:
                    raise RuntimeError(result["error"])
                return result["result"]
            finally:
                client.close()

        try:
            deadline = time.monotonic() + 20
            while time.monotonic() < deadline and vm.poll() is None:
                match = re.search(rb"http://127\.0\.0\.1:\d+/[\w=-]+/", log.read_bytes())
                if match:
                    endpoint = urlsplit(match.group().decode("ascii"))
                    isolates = rpc("getVM")["isolates"]
                    if isolates:
                        isolate = isolates[0]["id"]
                        if rpc("getIsolate")["pauseEvent"]["kind"] == "PauseStart":
                            break
                time.sleep(0.025)
            else:
                raise RuntimeError("The VM service did not enter PauseStart")
            yield rpc
            if expect is None:
                errors = [line for line in log.read_text(errors="replace").splitlines()
                          if "[ERROR:" in line or "EXCEPTION CAUGHT" in line]
                if errors:
                    raise RuntimeError("Flutter reported errors: " + str(errors[:3]))
            if expect is not None:
                rpc("resume")
                vm.wait(timeout=15)
                check(vm.returncode == 0 and expect in log.read_text().splitlines(),
                      "the original isolate runs the latest main()")
        finally:
            if vm.poll() is None:
                vm.kill()
                vm.wait()


def reload_libraries(rpc, update):
    start = time.perf_counter()
    report = rpc("reloadSources", rootLibUri=Path(update["delta"]).as_uri())
    duration = time.perf_counter() - start
    check(report["success"], "VM loaded " + ", ".join(update["deltaLibraries"]))
    return duration, report["details"]


def answer(rpc, expected, update=None):
    if update:
        reload_libraries(rpc, update)
    root = rpc("getIsolate")["rootLib"]
    result = rpc("invoke", targetId=root["id"], selector="answer", argumentIds="[]")
    check(result["valueAsString"] == str(expected), f"same isolate returns {expected}")


def flutter_delta(source):
    from benchmark_incremental import copy_host, session as flutter_session, verify

    flutter = Path(os.environ.get("FLUTTER_ROOT", ROOT / ".tools/flutter"))
    cpu = "arm64" if platform.machine().lower() in ("arm64", "aarch64") else "x64"
    platform_dir = {"darwin": "darwin-x64", "win32": f"windows-{cpu}"}.get(sys.platform, f"linux-{cpu}")
    engine = flutter / "bin/cache/artifacts/engine" / platform_dir
    tester = engine / ("flutter_tester.exe" if os.name == "nt" else "flutter_tester")
    with TemporaryDirectory(prefix="fllegado_reload_") as temp:
        project = Path(temp).resolve() / "FlLegado"
        copy_host(source, project)
        rules = project / "kotlin/ReadingRules.kt"
        original = rules.read_text(encoding="utf-8")
        formula = "fun lastBookPage(count: Int) = (count - 1) / 36"
        check(original.count(formula) == 1, "real FlLegado paging rule found")
        app = project / "build/kdart-kernel/flutter/app.dill"
        cmd = [tester, "--vm-service-port=0", "--vm-service-host=127.0.0.1", "--disable-vm-service-publication",
               "--start-paused", "--run-forever", "--flutter-assets-dir=" + str(project),
               "--icu-data-file-path=" + str(engine / "icudtl.dat"),
               "--enable-checked-mode", "--verify-entry-points", "--enable-software-rendering",
               "--skia-deterministic-rendering", "--non-interactive", "--use-test-fonts", "--disable-asset-fonts", app]

        def measure(rpc, expected):
            state = rpc("getIsolate")
            check(state["rootLib"]["uri"] == "package:fllegado/main.dart", "same Flutter root library")
            lib = next(lib for lib in state["libraries"] if lib["uri"] == "package:fllegado/kotlin.g.dart")
            value = rpc("invoke", targetId=lib["id"], selector="lastBookPage", argumentIds="[objects/int-73]")
            check(value["valueAsString"] == str(expected), f"FlLegado lastBookPage(73) returns {expected}")

        def heading(rpc, title):
            deadline = time.monotonic() + 15
            while time.monotonic() < deadline:
                state = rpc("getIsolate")
                if "ext.flutter.debugDumpRenderTree" in state.get("extensionRPCs", []):
                    tree = rpc("ext.flutter.debugDumpRenderTree")["data"]
                    if title in tree and "RenderErrorBox" not in tree:
                        print("PASS rendered", title, flush=True)
                        return
                time.sleep(0.025)
            raise RuntimeError("Flutter did not render the expected login heading")

        with flutter_session(project, True) as request:
            request(first=True)
            baseline = verify(project, "check")
            with paused_isolate(cmd) as rpc:
                measure(rpc, 2)
                for size in (24, 18, 36):
                    rules.write_text(original.replace(formula, formula.replace("36", str(size))), encoding="utf-8")
                    wall, update = request(action="delta")
                    check(update["status"] == "delta" and update["emittedBodies"] == 1,
                          "one changed implementation in the Flutter delta")
                    duration, details = reload_libraries(rpc, update)
                    print(f"compile {wall:.3f}s, reload {duration:.3f}s, saved {details['savedLibraryCount']}, "
                          f"replaced {details['loadedLibraryCount']}, bytes {details['receivedLibrariesBytes']}")
                    check(details["loadedLibraryCount"] == 1, "only the application library was replaced")
                    measure(rpc, 72 // size)
                check(update["moduleHash"] == baseline["module.dill"], "undo restores the original module")
                # Exercise the actual widget tree, including the kFlutter state objects.
                screen = project / "kotlin/Connect.kt"
                text = screen.read_text(encoding="utf-8")
                original_title = "登录 Legado Web"
                check(text.count('"' + original_title + '"') == 1, "real login heading found")
                rpc("resume")
                heading(rpc, original_title)
                for title in ("连接本地书架", "热重载测试", original_title):
                    screen.write_text(text.replace('"' + original_title + '"', '"' + title + '"'), encoding="utf-8")
                    wall, update = request(action="delta")
                    duration, details = reload_libraries(rpc, update)
                    start = time.perf_counter()
                    rpc("ext.flutter.reassemble")
                    heading(rpc, title)
                    print(f"compile {wall:.3f}s, reload {duration:.3f}s, "
                          f"reassemble and inspect {time.perf_counter() - start:.3f}s")
                check(update["moduleHash"] == baseline["module.dill"], "undo restores all UI implementations")
            request()
            check(verify(project, "check") == baseline, "the runnable application and navigation files are intact")


def exercise(project, name, folder):
    write_config(project, name, ["Main.kt", "Rules.kt"], sdk=True, units={"main": ["Main.kt"]})
    rules = project / "Rules.kt"
    (project / "Main.kt").write_text("fun answer() = step(42)\nfun main() = println(answer())", encoding="utf-8")
    rules.write_text("fun step(x: Int) = x + 1", encoding="utf-8")
    app = folder / "app.dill"
    module = folder / "module.dill"
    with session(project) as request:
        request()
        original = sha(app)
        previous = sha(module)
        executable = Path(DART).resolve().with_name("dartvm.exe" if os.name == "nt" else "dartvm")
        cmd = [executable, "--enable-vm-service=0/127.0.0.1", "--pause-isolates-on-start", app]
        with paused_isolate(cmd, expect="46") as rpc:
            answer(rpc, 43)
            for label, version in [(2, "step(x: Int) = x + 2"), (3, "step(x: Int) = x + 3"),
                                   (4, "step(x: Int, by: Int = 4) = x + by")]:
                rules.write_text("fun " + version, encoding="utf-8")
                update = request("delta")
                check(update["status"] == "delta" and sha(app) == original, "no complete app published by delta")
                check(update["baseModule"] == previous and sha(Path(update["delta"])) == update["deltaHash"],
                      "the delta is based on the last accepted module")
                previous = sha(Path(update["module"]))
                check(previous == update["moduleHash"], "the cached module matches its digest")
                check(len(update["deltaLibraries"]) == (2 if label == 4 else 1), "precise library closure")
                if label == 3:
                    check(update["reusedFir"] and update["reusedHost"], "recovery retains the last valid session")
                answer(rpc, 42 + label, update)
                if label == 2:
                    check(request("delta")["status"] == "up-to-date", "unchanged delta")
                    rules.write_text("fun step(x: Int) = missing", encoding="utf-8")
                    request("delta", error=True)
                    check(sha(Path(update["module"])) == previous and sha(app) == original,
                          "a rejected edit cannot change the active module or application")
        result = request("check")
        check(result["status"] == "promote" and not result["checked"] and result["emittedBodies"] == 0,
              "publishing the latest delta does not recompile Kotlin")
        check(sha(module) == previous and invoke(DART, app).strip() == "46", "the promoted app executes")
        check(not Path(update["delta"]).exists(), "retired delta was released")
        rules.write_text("fun step(x: Int, by: Int = 4) = x + by + 1", encoding="utf-8")
        pending = request("delta")
        Path(pending["module"]).write_bytes(b"broken")
        recovered = request("delta")
        check(recovered["deltaFallback"] == "changed-base" and invoke(DART, app).strip() == "47",
              "a damaged overlay forces a verified full component")
        before = module.stat()
        content = bytearray(module.read_bytes())
        content[-1] ^= 1
        module.write_bytes(content)
        os.utime(module, ns=(before.st_atime_ns, before.st_mtime_ns))
        check(request("check")["status"] == "invalid-cache", "same-mtime artifact corruption detected in session")
    stamp = app.stat().st_mtime_ns
    with session(project) as request:
        boot = request()
        check(boot.get("primed") and app.stat().st_mtime_ns == stamp, "a new session is warm before its first edit")
        rules.write_text("fun step(x: Int, by: Int = 4) = x + by + 2", encoding="utf-8")
        warm = request("check")
        check(warm["reusedFir"] and warm["reusedHost"] and invoke(DART, app).strip() == "48",
              "the first edit after disk recovery reuses both K2 and the platform")
        rules.write_text("var offset = 3\nfun step(x: Int) = x + offset", encoding="utf-8")
        request("check")
        rules.write_text("var offset = 3\nfun step(x: Int) = x + ::offset.get()", encoding="utf-8")
        linked = request("delta")
        check(linked.get("deltaFallback") == "dependencies" and invoke(DART, app).strip() == "45",
              "introducing the property runtime requests a full component")
        rules.write_text("var offset = 3\nfun step(x: Int) = x + ::offset.get() + 1", encoding="utf-8")
        check(request("delta")["status"] == "delta", "the new dependency component can be reused")
        request("check")
    compare_fresh(project, folder)


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--flutter", type=Path, help="also reload the real FlLegado application in flutter_tester")
    args = cli.parse_args()
    with TemporaryDirectory(prefix="delta_test_") as tmp:
        project = Path(tmp).resolve()
        name = project.name.replace("-", "_")
        output = ROOT / "build/kernel" / name
        if output.exists():
            sys.exit("Test output already exists")
        try:
            exercise(project, name, output / "vm")
        finally:
            if output.is_dir():
                shutil.rmtree(output)
    if args.flutter:
        flutter_delta(args.flutter.resolve())
