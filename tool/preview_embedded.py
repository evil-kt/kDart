"""IDE transport for the same compiler/VM session used by the macOS window."""
from http.client import HTTPException
import json
import os
from queue import Empty, Queue
import threading
import time

from .preview import Preview


def _input(command):
    parts = command.split()
    if not parts:
        return None
    kind, *args = parts
    if kind == "text" and len(args) == 1:
        return dict(state=kind, data=args[0])
    if kind == "key" and len(args) == 3 and args[0] in ("down", "up", "repeat"):
        return dict(state=kind, action=args[0], name=args[1], mods=args[2])
    if kind in ("tap", "move", "down", "drag", "up", "wheel") and len(args) == (4 if kind == "wheel" else 2):
        try:
            if all(0 <= float(v) <= 1 for v in args[:2]) and all(abs(float(v)) <= 32 for v in args[2:]):
                return dict(state=kind, **dict(zip(("x", "y", "dx", "dy"), args)))
        except ValueError:
            pass
    return None


def _read_commands(preview):
    queue = preview.commands
    pending = b""
    try:
        while chunk := os.read(0, 4096):
            pending += chunk
            while b"\n" in pending:
                line, pending = pending.split(b"\n", 1)
                cmd = line.decode("utf-8", errors="replace").strip()
                event = _input(cmd)
                if event is None:
                    queue.put(cmd)
                else:
                    window = preview.window
                    if window:
                        window.send(event)
                        if not window.streaming:
                            preview.dirty.set()
            if len(pending) > 65536:
                break
    finally:
        queue.put("stop")


def _capture(vm, width, height):
    # Inspector snapshots belong to a short-lived object group. Never hold
    # element IDs across a reload or ask macOS for desktop capture access.
    group = "kflutter-preview"
    try:
        root = vm.call("ext.flutter.inspector.getRootWidget", objectGroup=group)["result"]
        if not root:
            return None
        def image(widget):
            return vm.call("ext.flutter.inspector.screenshot", id=widget["valueId"],
                           width=width, height=height, margin=0, maxPixelRatio=1)["result"]
        frame = image(root)
        if frame:
            return frame
        tree = vm.call("ext.flutter.inspector.getRootWidgetSummaryTree", objectGroup=group)["result"]
        while tree:
            if tree.get("description") == "RawView":
                return image(tree)
            tree = next(iter(tree.get("children", ())), None)
        return None
    finally:
        vm.call("ext.flutter.inspector.disposeGroup", objectGroup=group)


class EmbeddedPreview(Preview):
    embedded = True

    def __init__(self, project, offline, timings):
        super().__init__(project, offline, timings)
        self.commands = Queue()
        self.sizes = (390, 760)
        self.capture_at = 0.0
        self.interactive_until = 0.0
        self.last = None
        self.dirty = threading.Event()
        threading.Thread(target=_read_commands, args=(self,), daemon=True).start()

    def schedule(self):
        self.capture_at = 0.0
        self.interactive_until = time.monotonic() + 1.0

    def notify(self, event, **details):
        super().notify(event, **details)
        if event in ("ready", "restart"):
            self.last = None
            self.resize()
        elif event in ("unchanged", "reload"):
            self.schedule()

    def resize(self):
        w, h = self.sizes
        self.window.send(dict(state="size", width=str(w), height=str(h)))
        self.schedule()

    def next_command(self):
        try:
            cmd = self.commands.get_nowait()
        except Empty:
            cmd = ""
        if cmd in ("stop", "reload", "restart"):
            return cmd
        fields = cmd.split()
        if self.window and cmd == "frame":
            self.last = None
            self.schedule()
        elif len(fields) == 3 and fields[0] == "size":
            try:
                w, h = int(fields[1]), int(fields[2])
                if 320 <= w <= 1920 and 320 <= h <= 1440:
                    self.sizes = (w, h)
                    if self.window:
                        self.resize()
            except ValueError:
                pass
        # With a live engine the socket carries fresh frames even while
        # this thread is compiling. Only use Inspector for a legacy/fallback host.
        if not self.window or self.window.streaming:
            return None
        if self.dirty.is_set():
            self.dirty.clear()
            self.schedule()
        now = time.monotonic()
        if now >= self.capture_at:
            self.capture_at = now + (0.12 if now < self.interactive_until else 1.0)
            try:
                frame = _capture(self.window.service, *self.sizes)
                if self.window.streaming:
                    return None
                if frame and frame != self.last:
                    print("KFLUTTER_FRAME " + frame, flush=True)
                    self.last = frame
                    self.interactive_until = now + 0.5
                elif not frame and now >= self.interactive_until:
                    raise RuntimeError("No renderable Flutter view")
            except (OSError, HTTPException, ValueError, RuntimeError, KeyError) as error:
                if now >= self.interactive_until:
                    self.notify("error", message=f"Flutter Inspector: {error}")
                    self.capture_at = now + 4.0
        return None
