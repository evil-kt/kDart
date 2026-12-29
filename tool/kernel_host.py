"""Compile real Dart dependencies and callers around the JVM-produced Kernel module."""
import json
from pathlib import Path
import platform
import re
import shutil
import subprocess
import sys

from .kernel_sdk import ROOT


def setup_target(project, folder, config, sdk, entry, alternate, kotlin_main, web, platform_file):
    if config.get("flutter"):
        package = json.loads((folder.parent / ".dart_tool/package_config.json").read_text(encoding="utf-8"))
        current = next(p for p in package["packages"] if p["rootUri"] == "../" or
                       p["rootUri"].rstrip("/") == folder.parent.as_uri())
        name = current["name"]
        minor = int(current["languageVersion"].split(".")[1])
    else:
        # A package URI gives a virtual Kotlin library the same identity under
        # relative and package: imports, independent of the sandbox directory.
        name = config["name"].lower().replace("-", "_")
        minor = int((sdk.root / "version").read_text().split(".")[1])
        config_path = folder / ".dart_tool/package_config.json"
        package = json.loads(config_path.read_bytes()) if config_path.is_file() else dict(configVersion=2, packages=[])
        entries = package["packages"]
        own = next((pkg for pkg in entries if pkg["rootUri"]=="../"), None)
        if own:
            name = own["name"]
            own["packageUri"] = "./"
            minor = int(own.get("languageVersion",f"3.{minor}").split(".")[1])
        else:
            entries.append(dict(name=name,rootUri="../",packageUri="./",languageVersion=f"3.{minor}"))
        (folder / ".dart_tool").mkdir(exist_ok=True)
        (folder / ".dart_tool/package_config.json").write_text(json.dumps(package), encoding="utf-8")
    spec = dict(package=name, languageMinor=minor, sdk=sdk.revision, web=web, entry=entry,
                kotlinMain=kotlin_main, alternate=bool(alternate))
    deps = config.get("kernelLibraries", {})
    if not isinstance(deps, dict):
        raise ValueError("kernelLibraries must map import names to path and uri")
    paths = {}
    spec["kernelLibraries"] = []
    for alias, library in deps.items():
        if not re.fullmatch(r"[A-Za-z][A-Za-z0-9_]*", alias) or not isinstance(library, dict):
            raise ValueError(f"Invalid binary library {alias}")
        if alias + ".dart" in config["libraries"] or alias in {"kotlin", "main", "kdart_properties", *config.get("units", {})}:
            raise ValueError(f"Conflicting library alias {alias}")
        uri = library.get("uri")
        if not isinstance(uri, str) or not uri:
            raise ValueError(f"Missing Kernel library URI for {alias}")
        if "path" in library:
            if not isinstance(library["path"], str):
                raise ValueError(f"Invalid Kernel dependency path for {alias}")
            file = (project / library["path"]).resolve()
        elif re.fullmatch(r"dart:[a-z][a-z0-9_]*", uri):
            file = platform_file.resolve()
        else:
            raise ValueError(f"Expected a .dill path for {uri}")
        if file.suffix != ".dill" or not file.is_file():
            raise ValueError(f"Missing Kernel binary {file}")
        if file not in paths:
            name = f"dependency-{len(paths)}.dill"
            paths[file] = name
            shutil.copyfile(file, folder / name)
        show = library.get("show", [])
        if not isinstance(show, list) or not all(isinstance(s, str) for s in show):
            raise ValueError("Expected a list of public names in show")
        spec["kernelLibraries"].append(dict(name=alias, file=paths[file], uri=uri, show=show,
                                            platform=file == platform_file.resolve()))
    (folder / "target.json").write_text(json.dumps(spec), encoding="utf-8")


def frontend(sdk, flutter, release):
    sdk_root = flutter / "bin/cache/artifacts/engine/common" / (
        "flutter_patched_sdk_product" if release else "flutter_patched_sdk")
    flags = ["--target=flutter", "--sdk-root=" + str(sdk_root) + "/", "--link-platform",
             "--packages=../.dart_tool/package_config.json",
             "-Ddart.vm.product=" + ("true" if release else "false")]
    if not release:
        flags.append("--enable-asserts")
    return [sdk.aot, sdk.server, *flags]


def js_options(flutter):
    if not flutter:
        return []
    directory = flutter / "bin/cache/flutter_web_sdk/kernel"
    if not (directory / "dart2js_platform.dill").exists():
        raise ValueError("The Flutter web SDK is missing. Use flutter precache --web")
    return [f"--platform-binaries={directory}", "-Ddart.vm.product=true",
            "-DFLUTTER_WEB_USE_SKIA=true", "-DFLUTTER_WEB_USE_SKWASM=false"]


def stock_platform(sdk, flutter, target):
    if target in ("js", "web"):
        directory = flutter / "bin/cache/flutter_web_sdk/kernel" if flutter else sdk.internal
        return directory / "dart2js_platform.dill"
    if flutter and target != "vm":
        return flutter / "bin/cache/artifacts/engine/common" / (
            "flutter_patched_sdk" if target == "flutter" else "flutter_patched_sdk_product") / "platform_strong.dill"
    return sdk.internal / "vm_platform.dill"


def copy_runtime(folder, source, name):
    target = folder / name
    if target.exists() or target.is_symlink():
        raise ValueError(f"Conflicting Dart library {target}")
    shutil.copyfile(ROOT / "kernel/runtime" / source, target)
    return target


def compile_dart(sdk, folder, target, flutter, entry, dest, *, modules=None):
    """The SDK resolves Dart imports and type-checks against binary Kotlin declarations."""
    if target in ("js", "web"):
        options = js_options(flutter)
        if modules:
            directory = folder.parent / ("platform-" + dest)
            directory.mkdir()
            shutil.copyfile(modules, directory / "dart2js_platform.dill")
            options = [o for o in options if not o.startswith("--platform-binaries=")]
            options.append(f"--platform-binaries={directory}")
        cmd = [sdk.dart, "compile", "js", *options, "--cfe-only", "-o", dest, entry]
    else:
        if flutter and target != "vm":
            cmd = frontend(sdk, flutter, target != "flutter")
        else:
            packages = "../.dart_tool" if flutter else ".dart_tool"
            cmd = [sdk.aot, sdk.server, "--target=vm", f"--sdk-root={sdk.root}/",
                   f"--platform={sdk.internal / 'vm_platform.dill'}", f"--packages={packages}/package_config.json"]
        if modules:
            cmd.extend([f"--import-dill={modules}", "--no-link-platform"])
        cmd.extend([f"--output-dill={dest}", entry])
    result = subprocess.run(cmd, cwd=folder, capture_output=True, text=True, encoding="utf-8")
    if result.returncode:
        diagnostics = [line for line in (result.stdout + "\n" + result.stderr).splitlines()
                       if not line.startswith(("result ", "+file:", "+package:", "+dart:"))]
        raise ValueError("Dart CFE failed\n" + "\n".join(diagnostics[:40]))


def compile_dependencies(driver, sdk, folder, target, flutter, config, record):
    plan = json.loads((folder / "dependencies.json").read_text(encoding="utf-8"))
    stock = stock_platform(sdk, flutter, target)
    imports = set(plan["imports"])
    if target != "vm" or not flutter:
        imports.update(plan["prefix"] + f for f in config["libraries"])
    if plan["properties"]:
        copy_runtime(folder, "properties.dart", "kdart_properties.dart")
    if record.prior_program(plan):
        return folder / "previous/base.dill"
    # The VM's platform ordinarily includes the SDK's dart: libraries.
    if (not flutter or target == "vm") and all(s.startswith("dart:") for s in imports):
        return stock
    if not imports:
        return stock
    for uri in imports:
        if not re.fullmatch(r"(dart:[a-z0-9_]+|package:[A-Za-z0-9_]+/(?:[A-Za-z0-9_]+/)*[A-Za-z0-9_]+\.dart)", uri):
            raise ValueError(f"Invalid dependency URI: {uri}")
    driver.run(driver.COMPILER, "--dill-imports", folder, stock)
    modules = folder / "imports.dill"
    # A source entry point is required by CFE. Supply directives only, no
    # function, class or property declaration. The exported SDK bootstrap is
    # a separate binary and both bootstrap libraries are discarded at link.
    root = "kdart_dependencies.dart"
    if (folder / root).exists():
        raise ValueError(f"Conflicting dependency file {root}")
    directives = [f"import '{uri}' as dep{i};" for i, uri in enumerate(sorted(imports))]
    directives.append("export 'kdart_platform.dart' show main;")
    (folder / root).write_text("\n".join(directives)+"\n", encoding="utf-8")
    compile_dart(sdk, folder, target, flutter, root, "host.dill", modules=modules)
    return folder / "host.dill"


def _mount(source, dest):
    try:
        dest.symlink_to(source, target_is_directory=source.is_dir())
    except OSError:
        if source.is_dir():
            shutil.copytree(source, dest)
        else:
            shutil.copyfile(source, dest)


def flutter_web(driver, sdk, folder, flutter, entry, kotlin_main, base_href):
    """Expose a private web platform to Flutter. The original SDK is read-only."""
    if not (base_href.startswith("/") and base_href.endswith("/")):
        raise ValueError("--base-href must start and end with '/'")
    if kotlin_main:
        copy_runtime(folder, "web_entry.dart", "kdart_web.dart")
        entry = "kdart_web.dart"
    runtime = flutter / "bin/cache/flutter_web_sdk"
    engine = folder.parent.parent / "engine"
    local = engine / "out/kdart/flutter_web_sdk"
    (local / "kernel").mkdir(parents=True)
    for name in ("flutter_js", "canvaskit", "lib", "libraries.json"):
        _mount(runtime / name, local / name)
    shutil.copyfile(folder / "app.dill", local / "kernel/dart2js_platform.dill")
    arch = "arm64" if platform.machine().lower() in ("arm64", "aarch64") else "x64"
    system = {"darwin": "macos-x64", "win32": f"windows-{arch}", "linux": f"linux-{arch}"}[sys.platform]
    prebuilt = engine / "flutter/prebuilts" / system
    prebuilt.mkdir(parents=True)
    _mount(sdk.root, prebuilt / "dart-sdk")
    driver.run(driver.flutter_sdk(), "--no-version-check", f"--local-engine-src-path={engine}", "--local-web-sdk=kdart",
               "build", "web", "--no-pub", "--no-web-resources-cdn", "--no-wasm-dry-run", "--no-tree-shake-icons",
               "--release", "-O2", "--source-maps", "--target", "lib/" + entry, "--base-href", base_href, cwd=folder.parent)
    entries = list((folder.parent / ".dart_tool/flutter_build").glob("*/app.dill"))
    if len(entries) != 1:
        raise ValueError("Expected one complete Flutter web entry component")
    return entries[0]


def link(driver, sdk, folder, target, flutter, config, entry, kotlin_main, base_href, output, record):
    dependencies = compile_dependencies(driver, sdk, folder, target, flutter, config, record)
    record.mark("host")
    if record.delta:
        driver.run(driver.COMPILER, "--dill-delta", folder, dependencies, stock_platform(sdk, flutter, target))
        record.mark("emit")
        return None
    # Nothing consumes the intermediate absolute-path component in a Kotlin-entry check.
    direct = record.worker and record.persist and kotlin_main and target in ("flutter", "vm")
    root = folder.parent if flutter else folder
    driver.run(driver.COMPILER, "--dill-emit", folder, dependencies, stock_platform(sdk, flutter, target),
               *(["--incremental"] if record.persist else []), *([root, output / "app.dill"] if direct else []))
    record.mark("emit")
    if target == "web":
        caller = flutter_web(driver, sdk, folder, flutter, entry, kotlin_main, base_href)
    elif not kotlin_main:
        caller = folder / "caller.dill"
        compile_dart(sdk, folder, target, flutter, entry, caller.name, modules=folder / "app.dill")
    else:
        caller = None
    if caller:
        driver.run(driver.COMPILER, "--dill-merge", folder, caller)
    record.mark("dartCaller")
    # Preserve the SDK's actual source paths only for local depfile generation.
    # Verification, VM execution and widget tests consume the portable file.
    if not direct:
        driver.run(driver.COMPILER, "--dill-publish", folder, root, output / "app.dill")
    record.mark("serialize")
    return json.loads((folder / "readback.json").read_text(encoding="utf-8"))
