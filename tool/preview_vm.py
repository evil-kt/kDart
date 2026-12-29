"""One visible macOS window and its authenticated loopback Dart VM service."""
from collections import deque
from http.client import HTTPConnection, HTTPException
import json
import os
from pathlib import Path
from queue import Empty, Queue
import re
import shutil
import subprocess
import sys
import threading
import time
from urllib.parse import urlencode, urlsplit

from .incremental import digest

# Do not accept a URL from an arbitrary application log line or expose the auth
# token to the status UI. The process and the VM must agree on the host PID.
SERVICE = re.compile(r"^(?:flutter: )?The Dart VM service is listening on (http://127\.0\.0\.1:\d+/[\w=-]+/)\s*$")


class Service:
    def __init__(self, url):
        self.endpoint = urlsplit(url)
        self.isolate = None

    def call(self, method, **args):
        if method != "getVM":
            args["isolateId"] = self.isolate
        connection = HTTPConnection("127.0.0.1", self.endpoint.port, timeout=12)
        try:
            connection.request("GET", self.endpoint.path + method + "?" + urlencode(args))
            response = connection.getresponse()
            if response.status != 200:
                raise RuntimeError(f"VM Service {method} returned HTTP {response.status}")
            reply = json.load(response)
        finally:
            connection.close()
        if "error" in reply:
            raise RuntimeError(f"{method}: {reply['error'].get('message', 'VM service error')}")
        return reply["result"]

    def ready(self, pid):
        vm = self.call("getVM")
        if vm.get("pid") != pid:
            raise RuntimeError("Unexpected Dart VM process")
        for isolate in vm.get("isolates", ()):
            self.isolate = isolate["id"]
            state = self.call("getIsolate")
            if "ext.flutter.reassemble" in state.get("extensionRPCs", ()):
                if "ext.flutter.didSendFirstFrameRasterizedEvent" in state["extensionRPCs"]:
                    return self.call("ext.flutter.didSendFirstFrameRasterizedEvent")["enabled"] == "true"
                return True
        return False


class Window:
    def __init__(self, bundle: Path, module: str):
        self.bundle = bundle
        self.module = module
        self.service = None
        self.commands = Queue()
        self._writer = threading.Lock()
        self.streaming = False
        self.messages = deque(maxlen=10)
        self.proc = None

    def start(self, embedded=False):
        binary = self.bundle / "Contents/MacOS/KFlutterPreview"
        storage = self.bundle.parent / "settings"
        storage.mkdir(exist_ok=True)
        self.proc = subprocess.Popen(
            [binary, "--enable-vm-service", "--vm-service-port=0", "--vm-service-host=127.0.0.1",
             "--disable-vm-service-publication", *(["--kflutter-embedded"] if embedded else [])],
            cwd=self.bundle.parent, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT, encoding="utf-8", errors="replace", bufsize=1,
            env=dict(os.environ, XDG_CONFIG_HOME=str(storage), APPDATA=str(storage)))
        self.reader = threading.Thread(target=self._read, daemon=True)
        self.reader.start()
        deadline = time.monotonic() + 35
        while self.running and time.monotonic() < deadline:
            if self.service:
                try:
                    if self.service.ready(self.proc.pid):
                        return
                except (ConnectionError, HTTPException):
                    pass
            time.sleep(0.05)
        raise RuntimeError("No live Flutter frame or VM service.\n" + "\n".join(self.messages))

    def _read(self):
        for line in self.proc.stdout:
            match = SERVICE.match(line)
            if match:
                self.service = Service(match[1])
            elif line.startswith("KFLUTTER_STREAM "):
                self.streaming = line.strip() == "KFLUTTER_STREAM live"
            elif line.strip() in ("KFLUTTER_COMMAND reload", "KFLUTTER_COMMAND restart"):
                self.commands.put(line.split()[-1])
            else:
                message = re.sub(r"(?:ws|http)://127\.0\.0\.1:\d+/\S+", "[local VM]", line.rstrip())
                self.messages.append(message[:500])
                print(message, file=sys.stderr, flush=True)

    @property
    def running(self):
        return self.proc is not None and self.proc.poll() is None

    def command(self):
        try:
            return self.commands.get_nowait()
        except Empty:
            return None

    def status(self, state, label, detail="", error=""):
        self.send(dict(state=state, label=label, detail=detail, error=error))

    def send(self, payload):
        # The input pump remains responsive while the watcher is compiling.
        with self._writer:
            if self.running and not self.proc.stdin.closed:
                try:
                    self.proc.stdin.write(json.dumps(payload, ensure_ascii=False) + "\n")
                    self.proc.stdin.flush()
                except BrokenPipeError:
                    pass

    def apply(self, stats):
        if stats["status"] == "up-to-date" and stats["moduleHash"] != self.module:
            raise RuntimeError("A different compilation was published outside the preview")
        if stats["status"] == "delta":
            path = Path(stats["delta"])
            if stats["baseModule"] != self.module or digest(path) != stats["deltaHash"]:
                raise RuntimeError("Dart VM and compiler no longer share a module")
            if stats["deltaLibraries"]:
                report = self.service.call("reloadSources", rootLibUri=path.resolve().as_uri())
                if not report.get("success"):
                    raise RuntimeError(f"Dart VM rejected update: {report.get('notices', [])}")
            self.module = stats["moduleHash"]
        self.service.call("ext.flutter.reassemble")

    def close(self):
        if self.proc:
            try:
                with self._writer:
                    self.proc.stdin.close()
            except BrokenPipeError:
                pass
            try:
                self.proc.wait(timeout=3)
            except subprocess.TimeoutExpired:
                self.proc.kill()
                self.proc.wait()
            self.reader.join(timeout=2)
            self.proc.stdout.close()
        shutil.rmtree(self.bundle)
