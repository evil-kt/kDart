"""Artifact ownership, reproducible input keys and build statistics for the Kernel driver."""
from contextlib import contextmanager
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import shutil
import time
from dataclasses import dataclass
from tempfile import TemporaryDirectory
from urllib.parse import unquote, urlsplit
from urllib.request import url2pathname

from .kernel_sdk import ROOT

VERSION = 2
STATE = ".kdart-cache"


def digest(path, memo=None, stat=None):
    # Only a live POSIX session may skip reading unchanged SDK files and artifacts.
    # st_ctime is metadata change time here (creation time on Windows). Never
    # apply this to project inputs, or use coarse timestamps as proof of identity.
    stamp = None
    if memo is not None and os.name == "posix":
        st = stat or os.stat(path)
        if st.st_ino and st.st_ctime_ns % 1_000_000:
            stamp = (st.st_dev, st.st_ino, st.st_ctime_ns, st.st_mtime_ns, st.st_size)
            if stamp in memo:
                return memo[stamp]
    h = hashlib.sha256()
    with open(path, "rb") as source:
        for chunk in iter(lambda: source.read(1024 * 1024), b""):
            h.update(chunk)
    value = h.hexdigest()
    if stamp is not None:
        if len(memo) > 32768:
            memo.clear()
        memo[stamp] = value
    return value


def fingerprint(value):
    return hashlib.sha256(json.dumps(value, sort_keys=True, separators=(",", ":")).encode()).hexdigest()


def _tree(root, *, products=False, sources=False, memo=None):
    if not root.is_dir():
        return None
    result = {}

    def scan(directory, prefix):
        with os.scandir(directory) as entries:
            for entry in entries:
                name = prefix + entry.name
                if products and name == STATE + "/manifest.json":
                    continue
                if entry.is_symlink() and (products or entry.is_dir()):
                    path = Path(entry.path)
                    if not products or not path.resolve(strict=True).is_relative_to(root):
                        raise ValueError(f"Nonlocal tree link: {path}")
                    result[name] = "link:" + str(path.readlink())
                elif entry.is_dir():
                    scan(entry.path, name + "/")
                elif not sources or entry.name.endswith((".dart", ".yaml", ".json")):
                    if products and not entry.is_file():
                        raise ValueError(f"Invalid cached product: {entry.path}")
                    result[name] = digest(entry.path, memo, entry.stat() if memo is not None else None)

    scan(root, "")
    return fingerprint(result)


def _packages(folder, web, memo):
    root_dir = folder if (folder / ".dart_tool/package_config.json").exists() else folder.parent
    config = root_dir / ".dart_tool/package_config.json"
    data = json.loads(config.read_bytes())
    entries = []
    for spec in data["packages"]:
        uri = urlsplit(spec["rootUri"])
        if uri.scheme not in ("", "file") or uri.netloc not in ("", "localhost"):
            raise ValueError("Non-local pub dependency")
        root = (config.parent / url2pathname(uri.path)).resolve()
        if root == root_dir:
            entries.append((spec["name"], spec.get("languageVersion"), spec.get("packageUri")))
        else:
            library = root / unquote(spec.get("packageUri", ""))
            pubspec = root / "pubspec.yaml"
            # A dependency may bundle fonts or assets outside lib/. Include
            # those packages in the Web build inputs even when Dart is unchanged.
            resources = None
            if web and pubspec.is_file() and re.search(r"\b(?:assets|fonts)\s*:", pubspec.read_text(encoding="utf-8")):
                resources = _tree(root)
            entries.append((spec, str(root), _optional(pubspec, memo), _tree(library, sources=not web, memo=memo), resources))
    return fingerprint(entries)


def _optional(file, memo=None):
    return digest(file, memo) if file.is_file() else None


def _environment(driver, sdk, flutter, project, folder, config, target, stock, memo):
    """Hash contents, never just mtimes. Native packaging is always run by the platform tools."""
    files = [ROOT / "kdart", ROOT / "pubspec.lock", ROOT / "pubspec.yaml", *(ROOT / "tool" / name for name in
             ("kernel_host.py", "kernel_backend.py", "kernel_sdk.py", "incremental.py", "session.py")),
             *sorted((ROOT / "tool").glob("*.dart")), sdk.server, sdk.dart, sdk.aot, stock]
    if config["libraries"] or (folder / "imports-request.json").is_file():
        files.append(driver.ANALYZER)
    if flutter:
        files += [flutter / "bin/cache/flutter_tools.snapshot", flutter / "bin/cache/engine.stamp",
                  folder.parent / "pubspec.yaml", folder.parent / "pubspec.lock"]
    target_config = json.loads((folder / "target.json").read_bytes())
    binaries = {spec["file"]: digest(folder / spec["file"]) for spec in target_config["kernelLibraries"]}
    compiler = _tree(ROOT / "build/install/kdart", memo=memo)
    worker = getattr(driver, "worker", None)
    if worker:
        worker.require_compiler(compiler)
    request = folder / "imports-request.json"
    imports = json.loads(request.read_bytes()) if request.is_file() else None
    if imports:
        for item in imports["imports"]:
            item.pop("origin", None)
    return fingerprint({
        "imports": imports,
        "schema": VERSION, "project": str(project), "manifest": digest(project / "kdart.json"),
        "target": target, "spec": target_config, "sdk": str(sdk.root), "version": sdk.revision,
        "verify": sdk.tool is not None, "java": os.environ.get("JAVA_HOME"), "machine": platform.platform(),
        "tools": [_optional(f, memo) for f in files],
        "compiler": compiler, "adapter": _tree(ROOT / "tool/kernel"),
        "runtime": _tree(ROOT / "kernel/runtime"), "sdkLib": _tree(sdk.root / "lib", sources=True, memo=memo),
        "analyzerSdk": [str(driver.DART), _optional(Path(driver.DART).resolve().parents[1] / "revision")],
        "dart": {f.relative_to(folder).as_posix(): digest(f) for f in folder.rglob("*.dart")},
        "packages": _packages(folder, target == "web", memo),
        "pubspec": [_optional(folder / name) for name in ("pubspec.yaml","pubspec.lock")],
        "surface": _optional(folder / "surface.json"),
        "alternate": digest(folder / target_config["entry"]) if target_config["alternate"] else None,
        "binaries": binaries,
    })


@contextmanager
def target_lock(base, name):
    # Serialize readers and publishers of the same target. The lock is released
    # on process termination, including after a failed tool invocation.
    with (base / ("." + name + ".lock")).open("a+b") as handle:
        if os.name == "nt":
            import msvcrt
            if handle.tell() == 0:
                handle.write(b"0")
                handle.flush()
            handle.seek(0)
            msvcrt.locking(handle.fileno(), msvcrt.LK_LOCK, 1)
        else:
            import fcntl
            fcntl.flock(handle.fileno(), fcntl.LOCK_EX)
        yield


@dataclass
class Overlay:
    """A private, verified module. It never replaces the runnable application."""
    temp: TemporaryDirectory
    folder: Path
    base: str
    products: str
    kotlin: dict

    @property
    def token(self):
        return fingerprint([self.base, self.products, self.kotlin])


class BuildRecord:
    def __init__(self, incremental, timings, target, mode, destination, worker=None):
        self.worker = worker
        self.memo = worker.hashes if worker and worker.live else None
        self.resume = False
        self.delta = False
        self.prime = False
        self.overlay = None
        self.checksum = None
        self.destination = destination
        self.locked = None
        self.enabled = incremental
        self.timings = timings
        self.target = target
        self.mode = mode
        self.started = self.last = time.perf_counter()
        self.times = {}
        self.details = dict(target=target, mode=mode, incremental=incremental,
                            status="cold" if incremental else "full", analyzerHit=False, hostHit=False)
        self.valid = False
        self.same = False
        self.hit = False
        self.reuse_component = False
        self.inputs = None
        self.persist = incremental

    def prepare_packages(self, candidate, offline):
        # Only the analysis-only path can dispense with Flutter's other
        # generated files. Tests and packaging always ask Flutter to prepare them.
        lock = candidate / "pubspec.lock"
        # A live session already validates the locked package graph on every edit.
        use_lock = offline or (self.worker and self.worker.live)
        if not self.enabled or self.mode not in ("check", "test") or not use_lock or not lock.is_file():
            return False
        spec = candidate / "pubspec.yaml"
        if re.search(r"^\s*(path|git|dependency_overrides|workspace|resolution)\s*:", spec.read_text(encoding="utf-8"), re.M):
            return False
        sdk = Path(os.environ["FLUTTER_ROOT"])
        self.locked = fingerprint([VERSION, digest(spec), digest(lock), str(sdk),
                                   _optional(sdk / "bin/cache/dart-sdk/revision"),
                                   _optional(sdk / "bin/cache/flutter_tools.snapshot", self.memo),
                                   os.environ.get("PUB_CACHE"), os.environ.get("PUB_HOSTED_URL")])
        self.details["packagesHit"] = False
        if self.mode != "check":
            return False
        directory = self.destination / STATE
        try:
            if directory.is_symlink() or self.destination.is_symlink():
                return False
            data = json.loads((directory / "manifest.json").read_bytes())
            if data.pop("checksum", None) != fingerprint(data) or data.get("locked") != self.locked:
                return False
            packages = directory / "package_config.json"
            if packages.is_symlink() or data.get("packageHash") != digest(packages):
                return False
            metadata = json.loads(packages.read_bytes())
            roots = [e["rootUri"] for e in metadata["packages"]]
            if roots.count("../") != 1 or any(u != "../" and not u.startswith("file:") for u in roots):
                return False
            if any(not Path(url2pathname(urlsplit(u).path)).is_dir() for u in roots if u != "../"):
                return False
            dest = candidate / ".dart_tool/package_config.json"
            dest.parent.mkdir(exist_ok=True)
            shutil.copyfile(packages, dest)
            self.details["packagesHit"] = True
            return True
        except (KeyError, AttributeError, ValueError, OSError, TypeError):
            return False

    def mark(self, key):
        end = time.perf_counter()
        self.times[key] = round(end - self.last, 6)
        self.last = end

    def open(self, driver, sdk, flutter, project, folder, config, stock, destination, base_href):
        self.folder = folder
        self.manifest_hash = digest(project / "kdart.json")
        if driver.read_config(project) != config:
            raise ValueError("Project manifest changed during compilation")
        self.project = project
        self.config = config
        self.destination = destination
        self.mark("prepare")
        if not self.enabled:
            return
        try:
            env = _environment(driver, sdk, flutter, project, folder, config, self.target, stock, self.memo)
            kotlin = {name: digest(folder / name) for name in config["kotlin"]}
            assets = None
            if self.target == "web":
                assets = fingerprint([base_href, *[_tree(folder.parent / d) for d in ("web","assets","fonts")],
                                      _tree(flutter / "bin/cache/flutter_web_sdk"),
                                      _tree(flutter / "bin/cache/artifacts/material_fonts")])
            self.inputs = dict(environment=env, kotlin=kotlin, assets=assets)
        except (ValueError, OSError):
            self.details["status"] = "uncacheable"
            self.persist = False
            self.mark("validate")
            return
        self.details["changed"] = sorted(kotlin)
        state = destination / STATE / "manifest.json"
        try:
            if not state.is_file():
                return
            self.details["status"] = "invalid-cache"
            if destination.is_symlink() or state.parent.is_symlink() or state.is_symlink():
                return
            data = json.loads(state.read_bytes())
            if not isinstance(data, dict) or data.pop("checksum", None) != fingerprint(data):
                return
            prior = data["inputs"]
            if prior["environment"] != env:
                self.details["status"] = "environment"
                return
            if data["products"] != _tree(destination, products=True, memo=self.memo):
                return
            report = json.loads((destination / "kernel-report.json").read_bytes())
            if not report["verified"] or report["sourceHashes"] != prior["kotlin"]:
                return
            self.valid = True
            self.checksum = fingerprint(data)
            self.same = prior["kotlin"] == kotlin
            self.details["changed"] = sorted(f for f in kotlin if prior["kotlin"].get(f) != kotlin[f])
            self.details["status"] = "partial"
            self.details["analyzerHit"] = bool(config["libraries"]) or (folder / "imports-request.json").is_file()
            # Never cache the execution of programs, widget tests, native builds or signing.
            self.hit = self.same and (self.mode in ("check","generate") or
                self.mode in ("build", "run") and self.target == "web" and data["mode"] in ("build", "run")
                and prior["assets"] == assets)
            self.reuse_component = self.same and (
                self.mode == "test" and self.target == "flutter" or self.target in ("vm", "js"))
            if self.hit or self.reuse_component:
                status = "up-to-date" if self.hit else "retest" if self.mode == "test" else "reuse-component"
                self.details.update(status=status, hostHit=True, checked=[],
                                    affected=[], signatureChanges=0, relocatedBodies=0, reusedBodies=report["bodies"],
                                    emittedBodies=0)
        except (OSError, KeyError, TypeError, ValueError, AttributeError):
            self.valid = self.same = self.hit = self.reuse_component = False
            self.details["status"] = "invalid-cache"
        finally:
            self.mark("validate")

    def select_overlay(self, sdk, kotlin_main):
        if not self.worker or not self.worker.live:
            return
        request = self.worker.delta
        previous = self.worker.overlay
        if (not request and self.hit and self.worker.published is None and kotlin_main
                and self.target in ("vm", "flutter") and not sdk.tool
                and not json.loads(self.previous("target.json").read_bytes()).get("cyclic")):
            # Pay JVM and source-session startup while opening the editor. Rebuild
            # only in the transaction directory, keeping published files untouched.
            self.prime = True
            self.hit = self.reuse_component = False
            self.details["primed"] = True
            return
        if not request and (previous is None or self.hit):
            return
        reason = None
        if not self.valid:
            reason = "no-verified-base"
        elif not kotlin_main or self.target not in ("vm", "flutter") or sdk.tool:
            reason = "full-link-required"
        elif json.loads(self.previous("target.json").read_bytes()).get("cyclic"):
            reason = "cyclic-dart"
        if reason is None and previous is not None:
            try:
                if previous.base != self.checksum or previous.products != _tree(previous.folder, products=True, memo=self.memo):
                    reason = "changed-base"
            except (OSError, ValueError):
                reason = "changed-base"
        if reason:
            if request:
                self.details["deltaFallback"] = reason
            return
        self.delta = request
        self.overlay = previous
        if previous is not None:
            self.same = previous.kotlin == self.inputs["kotlin"]
            self.hit = request and self.same
            self.reuse_component = False
            self.details["changed"] = sorted(f for f, sha in self.inputs["kotlin"].items()
                                             if previous.kotlin.get(f) != sha)
            if not self.hit:
                self.details["status"] = "promote" if self.same else "partial"
        if self.hit:
            self.details.update(status="up-to-date", checked=[], affected=[], signatureChanges=0,
                                relocatedBodies=0, emittedBodies=0, deltaLibraries=[],
                                moduleHash=digest(self.previous("module.dill"), self.memo))

    def begin_compile(self):
        if self.worker:
            token = self.overlay.token if self.overlay else self.checksum
            self.resume = self.valid and token is not None and self.worker.published == token
            self.worker.published = None

    def rejected_source(self):
        # The worker's InvalidSource response precedes any new FIR snapshot,
        # lowering or Kernel write. The last acknowledged state is still valid.
        if self.resume:
            self.worker.published = self.overlay.token if self.overlay else self.checksum

    def committed(self):
        if self.worker:
            self.worker.replace_overlay(None)
            if self.worker.live and self.persist:
                self.worker.published = self.checksum

    def previous(self, name, cached=False):
        if self.overlay and name in {"module.dill", "kernel.json", "lowering.json", "frontend.json", "fir.json"}:
            return self.overlay.folder / name
        return (self.destination / STATE if cached else self.destination) / name

    def _stage(self, name, cached=False):
        directory = self.folder / "previous"
        directory.mkdir(exist_ok=True)
        source = self.previous(name, cached)
        # Only compiler-owned, verified, read-only inputs are linked. Short-lived
        # overlays can point to an immutable base without changing its link count.
        if self.worker:
            try:
                if self.delta:
                    (directory / name).symlink_to(source)
                else:
                    os.link(source, directory / name)
                return
            except OSError:
                pass
        shutil.copyfile(source, directory / name)

    def bindings(self):
        if not self.valid:
            return None
        self._stage("frontend.json",True)
        return json.loads(self.previous("analyzer.json").read_bytes())

    def restore_frontend(self):
        if not self.same or self.prime:
            return False
        for name in ("kernel.json", "fir.json", "dependencies.json"):
            shutil.copyfile(self.previous(name), self.folder / name)
        for directory in ("bindings", "sdk"):
            if self.previous(directory).is_dir():
                shutil.copytree(self.previous(directory), self.folder / directory)
        shutil.copyfile(self.previous("frontend.json", True), self.folder / "frontend.json")
        (self.folder / "frontend-stats.json").write_text(json.dumps(dict(
            reason="same-kotlin", checked=[], parsed=[], loweredFiles=[], reused=list(self.inputs["kotlin"]))), encoding="utf-8")
        return True

    def prior_program(self, plan):
        if not self.valid:
            return False
        target = json.loads((self.folder / "target.json").read_bytes())
        if (target.get("cyclic") or target != json.loads(self.previous("target.json").read_bytes()) or
                plan != json.loads(self.previous("dependencies.json").read_bytes())):
            self.details["status"] = "relink"
            if self.delta:
                self.delta = False
                self.details["deltaFallback"] = "dependencies"
            return False
        self._stage("module.dill")
        self._stage("kernel.json")
        self._stage("lowering.json",True)
        if self.previous("base.dill",True).is_file():
            self._stage("base.dill",True)
            self.details["hostHit"] = True
            return True
        return False

    def check_sources(self):
        if not self.persist:
            return
        root = self.project / "kotlin" if self.config.get("layout") == "flutter" else self.project
        if digest(self.project / "kdart.json") != self.manifest_hash:
            raise ValueError("Project manifest changed during compilation")
        for name, expected in self.inputs["kotlin"].items():
            if digest(root / name) != expected:
                raise ValueError(f"Source changed during compilation: {name}")

    def statistics(self):
        frontend = json.loads((self.folder / "frontend-stats.json").read_bytes())
        lower = json.loads((self.folder / "kernel-stats.json").read_bytes())
        self.details.update(checked=frontend["checked"], frontendReason=frontend["reason"],
                            parsed=frontend.get("parsed"), reusedFir=frontend.get("reusedFir", 0),
                            loweredFiles=frontend.get("loweredFiles"), reusedHost=lower.get("reusedHost", False),
                            emittedBodies=lower["emittedBodies"], reusedBodies=lower["reusedBodies"],
                            relocatedBodies=lower["relocatedBodies"],
                            affected=lower["invalidatedFiles"], signatureChanges=len(lower["changedSignatures"]))
        return frontend, lower

    def finish_prime(self, output):
        for name in ("app.dill", "module.dill", "kernel.json", "fir.json", "links.json", "verified.json"):
            if digest(output / name, self.memo) != digest(self.previous(name), self.memo):
                raise ValueError("Session warm-up differs from the verified build in " + name)
        self.statistics()
        self.check_sources()
        self.committed()
        self.finish()

    def publish_delta(self, output, units):
        """Keep the preceding delta valid on any failure, including a concurrent edit."""
        parent = self.previous("module.dill")
        previous_hash = digest(parent, self.memo)
        for name in ("frontend.json", "module.dill", "kernel.json", "delta.dill", "fir.json"):
            (self.folder / name).rename(output / name)
        (self.folder / "next/lowering.json").rename(output / "lowering.json")
        self.statistics()
        self.check_sources()
        temp = TemporaryDirectory(prefix="delta-", dir=self.destination.parent)
        try:
            result = Path(temp.name) / "result"
            output.rename(result)
            products = _tree(result, products=True, memo=self.memo)
            current = Overlay(temp, result, self.checksum, products, self.inputs["kotlin"])
            info = dict(delta=str(result / "delta.dill"), module=str(result / "module.dill"),
                        baseModule=previous_hash, moduleHash=digest(result / "module.dill", self.memo),
                        deltaHash=digest(result / "delta.dill", self.memo), deltaLibraries=units)
        except BaseException:
            temp.cleanup()
            raise
        self.worker.replace_overlay(current)
        self.worker.published = current.token
        self.details.update(status="delta", **info)
        print("KDART_DELTA " + json.dumps(info, ensure_ascii=False, sort_keys=True), flush=True)

    def save(self, output, report):
        self.check_sources()
        if not self.persist:
            self.details.update(checked=report["files"], emittedBodies=report["bodies"], reusedBodies=0, relocatedBodies=0)
            return
        cache = output / STATE
        if not self.reuse_component:
            (self.folder / "next").rename(cache)
            (self.folder / "frontend.json").rename(cache / "frontend.json")
            frontend, lower = self.statistics()
            write_stats = dict(frontend=frontend, kernel=lower, build=self.details)
            (cache / "plan.json").write_text(json.dumps(write_stats, indent=2, ensure_ascii=False)+"\n",encoding="utf-8")
        if self.locked:
            shutil.copyfile(self.folder.parent / ".dart_tool/package_config.json",cache / "package_config.json")
        data = dict(inputs=self.inputs, mode=self.mode, products=_tree(output, products=True, memo=self.memo),
                    locked=self.locked, packageHash=_optional(cache / "package_config.json"))
        self.checksum = data["checksum"] = fingerprint(data)
        (cache / "manifest.json").write_text(json.dumps(data,ensure_ascii=False)+"\n",encoding="utf-8")

    def finish(self):
        self.mark("publish")
        self.details.update(seconds=round(self.last-self.started,6), phases=self.times)
        if self.enabled:
            print("Incremental",self.details["status"],"K2 checked",len(self.details.get("checked",[])),
                  "Kernel emitted",self.details.get("emittedBodies","all"),"reused",self.details.get("reusedBodies",0),
                  "relocated", self.details.get("relocatedBodies",0),
                  flush=True)
        if "deltaFallback" in self.details:
            print("KDART_RESTART", self.details["deltaFallback"], flush=True)
        if self.timings:
            print("KDART_STATS "+json.dumps(self.details,ensure_ascii=False,sort_keys=True),flush=True)
