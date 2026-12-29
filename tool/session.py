"""A foreground compiler session, scoped to the lifetime of the command's stdin."""
import contextlib
import json
import os
from pathlib import Path
import subprocess
import sys


class CompilerWorker:
    def __init__(self, executable, *, live):
        self.executable = executable
        self.process = None
        self.compiler = None
        self.live = live
        # The worker may only reuse memory corresponding to a committed manifest.
        self.published = None
        self.hashes = {}
        self.delta = False
        self.overlay = None

    def replace_overlay(self, overlay):
        previous, self.overlay = self.overlay, overlay
        if previous is not None:
            previous.temp.cleanup()

    def require_compiler(self, fingerprint):
        if self.compiler is not None and self.compiler != fingerprint:
            self.close()
        self.compiler = fingerprint

    def close(self):
        self.published = None
        self.replace_overlay(None)
        if self.process is None:
            return
        process, self.process = self.process, None
        process.stdin.close()
        try:
            process.wait(timeout=10)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait()
        process.stdout.close()

    def environment(self):
        # C1 has a lower startup cost on short-lived HotSpot workers. An editing
        # session benefits from the regular optimizing JIT. Respect JVM overrides.
        if self.live or any(key in os.environ for key in
                            ("KDART_OPTS", "JAVA_OPTS", "JDK_JAVA_OPTIONS", "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS")):
            return None
        home = os.environ.get("JAVA_HOME")
        if home:
            try:
                release = (Path(home) / "release").read_text(encoding="utf-8").lower()
                if "graalvm_version=" in release or 'jvm_variant="hotspot"' in release:
                    return dict(os.environ, KDART_OPTS="-XX:TieredStopAtLevel=1")
            except OSError:
                pass
        return None

    def run(self, command):
        if self.process is None or self.process.poll() is not None:
            # A replacement JVM can recover a verified overlay from disk.
            if self.process is not None:
                self.process.stdin.close()
                self.process.stdout.close()
            self.process = subprocess.Popen([self.executable, "--worker"], stdin=subprocess.PIPE,
                                            stdout=subprocess.PIPE, text=True, encoding="utf-8",
                                            env=self.environment())
        proc = self.process
        proc.stdin.write(json.dumps([str(a) for a in command[1:]]) + "\n")
        proc.stdin.flush()
        for line in proc.stdout:
            if line.startswith("KDART_RESULT "):
                code = int(line.split()[1])
                if code:
                    raise subprocess.CalledProcessError(code, command)
                return
            print(line, end="", flush=True)
        raise subprocess.CalledProcessError(proc.wait() or 1, command)


@contextlib.contextmanager
def compiler_worker(driver, *, live=False):
    driver.worker = CompilerWorker(driver.COMPILER, live=live)
    try:
        yield
    finally:
        worker, driver.worker = driver.worker, None
        worker.close()


def check_session(driver, action):
    """The initial check runs immediately. Each empty line or 'check' requests one new transaction."""
    with compiler_worker(driver, live=True):
        if sys.stdin.isatty():
            print("Enter to check, delta for a library update, quit to stop.", flush=True)
        while True:
            try:
                action()
                status = "ok"
            except (ValueError, KeyError, TypeError, OSError, subprocess.CalledProcessError) as error:
                if not isinstance(error, subprocess.CalledProcessError):
                    print("kDart:", error, file=sys.stderr, flush=True)
                status = "error"
            print("KDART_SESSION", status, flush=True)
            line = sys.stdin.readline()
            if not line or line.strip() in ("quit", "exit"):
                if status == "error":
                    raise SystemExit(1)
                return
            if line.strip() not in ("", "check", "delta"):
                raise ValueError("Expected check, delta or quit on session stdin")
            driver.worker.delta = line.strip() == "delta"
