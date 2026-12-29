"""Resolve the target SDK's own Kernel libraries, separately from analyzer and app packages."""
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tarfile
from tempfile import TemporaryDirectory
from urllib.parse import urljoin
from urllib.request import urlopen

ROOT = Path(__file__).resolve().parents[1]
ADAPTER = ROOT / "tool/kernel"
PINNED = {
    # The Dart and Flutter SDKs used by the VM, web and Flutter integration suites.
    "5c0d316d3a95d591473122071ac829c1b04b2d23": "29cd3788b84fc3be8b222b9b8e8646e7da22688a7843a429e48c0607674c6ab6",
    "d3a238dfe09ec01d7a421364e6bca21e8d677ad3": "eb7c86ff1ee76c276b100880258ddd44f23e3b12f3f424db1fd291aba4fb2dcf",
}


def sdk_packages(revision, offline):
    override = os.environ.get("KDART_KERNEL_SOURCES")
    cache = Path(override).resolve() if override else ROOT / ".tools/kernel"
    source = cache / revision
    if override and not source.is_dir():
        source = cache
    if (source / "pkg/kernel/lib/ast.dart").is_file():
        if (source / "ready").is_file():
            actual = (source / "ready").read_text().strip()
        elif override:
            actual = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=source, text=True).strip()
        else:
            raise ValueError(f"Incomplete Kernel cache: {source}")
        if actual != revision or not (source / "pkg/_fe_analyzer_shared/lib").is_dir():
            raise ValueError(f"Kernel sources do not match SDK {revision}")
        return source / "pkg"
    if offline or override or revision not in PINNED:
        raise ValueError(
            f"Missing Kernel sources for Dart SDK {revision}. Set KDART_KERNEL_SOURCES to its SDK source checkout"
            + (" or run once without --offline" if offline and not override and revision in PINNED else "")
        )
    cache.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory(dir=cache) as stage:
        archive = Path(stage) / "sdk.tar.gz"
        url = f"https://codeload.github.com/dart-lang/sdk/tar.gz/{revision}"
        print(f"Fetching Kernel libraries for Dart SDK {revision[:10]}", flush=True)
        with urlopen(url, timeout=150) as response, archive.open("wb") as output:
            shutil.copyfileobj(response, output)
        checksum = hashlib.sha256()
        with archive.open("rb") as stream:
            for chunk in iter(lambda: stream.read(1024 * 1024), b""):
                checksum.update(chunk)
        if checksum.hexdigest() != PINNED[revision]:
            raise ValueError(f"Unexpected checksum for {url}. Provide a matching SDK checkout.")
        folder = Path(stage) / revision
        with tarfile.open(archive) as packed:
            for item in packed:
                path = Path(item.name)
                if not item.isfile() or path.parts[0] != f"sdk-{revision}" or ".." in path.parts:
                    continue
                relative = Path(*path.parts[1:])
                if relative.as_posix() != "LICENSE" and not relative.as_posix().startswith(
                    ("pkg/kernel/lib/", "pkg/_fe_analyzer_shared/lib/")
                ):
                    continue
                target = folder / relative
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(packed.extractfile(item).read())
        (folder / "ready").write_text(revision)
        if not source.exists():
            folder.rename(source)
    return source / "pkg"


class Sdk:
    def __init__(self, path, offline):
        self.root = Path(path).resolve()
        self.revision = (self.root / "revision").read_text().strip()
        if len(self.revision) != 40 or any(c not in "0123456789abcdef" for c in self.revision):
            raise ValueError("Expected the revision of a Dart SDK release")
        self.dart = self.root / "bin" / ("dart.exe" if os.name == "nt" else "dart")
        self.aot = self.root / "bin" / ("dartaotruntime.exe" if os.name == "nt" else "dartaotruntime")
        self.server = self.root / "bin/snapshots/frontend_server_aot.dart.snapshot"
        self.internal = self.root / "lib/_internal"
        self.compiler = ROOT / "build/install/kdart/bin" / ("kdart.bat" if os.name == "nt" else "kdart")
        self.tester = ADAPTER / "test_server.dart"
        self.tool = None
        # The SDK reference implementation is a second opinion in CI.
        # Ordinary builds and flutter_tester use the Kotlin reader alone.
        if os.environ.get("KDART_VERIFY_SDK") == "1":
            self.packages = sdk_packages(self.revision, offline)
            self.tool = self._compile_adapter()

    def _compile_adapter(self):
        # The tool and its package map never enter the user's pubspec, package map or final program.
        folder = ROOT / "build/kernel-tools" / self.revision
        folder.mkdir(parents=True, exist_ok=True)
        config = ROOT / ".dart_tool/package_config.json"
        meta = next(p for p in json.loads(config.read_text())["packages"] if p["name"] == "meta")
        meta["rootUri"] = urljoin(config.as_uri(), meta["rootUri"])
        entries = [meta] + [
            dict(name=name, rootUri=(self.packages / name).as_uri() + "/", packageUri="lib/", languageVersion=language)
            for name, language in [("kernel", "3.13"), ("_fe_analyzer_shared", "3.11")]
        ]
        packages = json.dumps(dict(configVersion=2, packages=entries)).encode()
        sources = [ADAPTER / "main.dart", ADAPTER / "audit.dart"]
        stamp = hashlib.sha256(packages + self.revision.encode())
        for src in sources:
            stamp.update(src.name.encode())
            stamp.update(src.read_bytes())
        tool = folder / (stamp.hexdigest() + ".dill")
        if not tool.exists():
            with TemporaryDirectory(dir=folder) as tmp:
                work = Path(tmp)
                for src in sources:
                    shutil.copyfile(src, work / src.name)
                (work / ".dart_tool").mkdir()
                (work / ".dart_tool/package_config.json").write_bytes(packages)
                # Analyze in the same private package as the adapter. The
                # application's analyzer dependency has a different SDK API.
                subprocess.run([self.dart, "analyze", "--fatal-infos", "."], cwd=work, check=True)
                cmd = [self.dart, "compile", "kernel", "-Dsdk_hash=" + self.revision[:10], "main.dart", "-o", "tool.dill"]
                subprocess.run(cmd, cwd=work, check=True)
                (work / "tool.dill").replace(tool)
        return tool

    def _read(self, command, file, *extra):
        return json.loads(subprocess.check_output(
            [self.compiler, command, file.resolve(), self.revision, *extra], text=True, encoding="utf-8"
        ))

    def audit_aot(self, folder, path):
        name = json.loads((folder / "kmr.json").read_text(encoding="utf-8"))["name"]
        result = self._read("--dill-aot", path, name)
        if self.tool:
            subprocess.run([self.dart, self.tool, "audit-aot", self.revision, path],
                           cwd=folder, check=True)
            if result != json.loads((folder / "aot-report.json").read_text()):
                raise ValueError("Kotlin and SDK readers disagree on the AOT component")
        return result

    def inspect(self, folder, report, actual=None):
        """Reopen the actual output, independent of the compiler's declarations and body table."""
        if report["sdk"] != self.revision:
            raise ValueError(f"Kernel uses a different SDK revision: {report['sdk']}")
        if actual is None:
            actual = self._read("--dill-read", folder / "app.dill")
        if self.tool:
            reference = json.loads(subprocess.check_output(
                [self.dart, self.tool, "inspect", self.revision, "app.dill"], cwd=folder, text=True, encoding="utf-8"
            ))
            if actual != reference:
                raise ValueError("Kotlin and SDK readers disagree on the application component")
        if (any(actual[k] != report[k] for k in ("byFile", "bodies", "classes", "constructors"))
                or actual["libraries"] != len(report["libraries"])):
            raise ValueError(f"Serialized Kernel does not match the planned implementations in {folder}")
        return actual


if __name__ == "__main__":
    import argparse

    parser = argparse.ArgumentParser(description="Read back published kDart Kernel artifacts and verify their Kotlin sources.")
    parser.add_argument("--sdk", type=Path, required=True, help="Dart SDK corresponding to the target")
    parser.add_argument("folders", nargs="+", type=Path)
    parser.add_argument("--verify-sdk", action="store_true", help="also use the SDK's package:kernel verifier")
    args = parser.parse_args()
    if args.verify_sdk:
        os.environ["KDART_VERIFY_SDK"] = "1"
    sdk = Sdk(args.sdk, offline=True)
    for folder in args.folders:
        report = json.loads((folder / "kernel-report.json").read_text(encoding="utf-8"))
        actual = sdk.inspect(folder, report)
        print(f"PASS {folder.name}/app.dill: {actual['bodies']} Kotlin implementations, "
              f"{actual['libraries']} libraries, entry {actual['entry']}", flush=True)
