"""Run the same two plugin zips with the target product's actual Kotlin plugin in an isolated profile."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import zipfile

here = Path(__file__).resolve().parent
kdart = here.parents[1]
build = here / "build"
cli = argparse.ArgumentParser(description=__doc__)
cli.add_argument("ide", type=Path)
cli.add_argument("--fresh", action="store_true", help="invoke Tools | Sync kDart Project without cached headers")
cli.add_argument("--shelf", action="store_true", help="use the mixed Kotlin/Dart example")
cli.add_argument("--gui", action="store_true", help="require a real, visible IDE tool window")
cli.add_argument("--preview", action="store_true", help="exercise the embedded macOS engine and save/reload loop")
cli.add_argument("project", type=Path, nargs="?", default=kdart.parent / "FlLegado")
opts = cli.parse_args()
if opts.shelf and opts.preview:
    cli.error("The shelf example has no Flutter entry")
if opts.gui and not os.environ.get("JAVA_HOME"):
    os.environ["JAVA_HOME"] = subprocess.check_output(["/usr/libexec/java_home", "-v", "21"], text=True).strip()
home = opts.ide.resolve()
host = opts.project.resolve()
product = json.loads((home / "Resources/product-info.json").read_text())
launch = product["launch"][0]
tag = product["productCode"]
with tempfile.TemporaryDirectory(prefix="kdart-ide-", dir=build) as temp:
    box = Path(temp)
    sample = box / "FlLegado"
    if opts.shelf:
        shutil.copytree(kdart / "examples/shelf", sample, ignore=shutil.ignore_patterns("build", ".idea"))
    for name in (() if opts.shelf else ("kotlin", "apple", "assets", "macos")):
        shutil.copytree(host / name, sample / name)
    for name in (() if opts.shelf else ("kdart.json", "pubspec.yaml", "pubspec.lock")):
        shutil.copyfile(host / name, sample / name)
    output = Path("build/kdart-kernel/flutter")
    if not opts.shelf and not opts.fresh:
        shutil.copytree(host / output, sample / output,
                        ignore=shutil.ignore_patterns("*.dill", "kernel.json", "frontend.json"))
    config = box / "config"
    config.mkdir()
    (config / "disabled_plugins.txt").write_text("com.google.tools.ij.aiplugin\ncom.google.lightbuild.aiplugin\n")
    plugins = box / "plugins"
    probe = plugins / "probe/lib"
    probe.mkdir(parents=True)
    shutil.copy2(build / "libs/kdart-probe.jar", probe)
    for name in ("kmr", "kDart"):
        archive = kdart / "build/ide-plugins" / (name + ".zip")
        print(f"{tag} {archive.name} {hashlib.sha256(archive.read_bytes()).hexdigest()}", flush=True)
        with zipfile.ZipFile(archive) as z:
            z.extractall(plugins)
    args = [str((home / "Resources" / launch.get("javaExecutablePath", "../jbr/Contents/Home/bin/java")).resolve())]
    args += [v.replace("$APP_PACKAGE", str(home.parent)).replace("$IDE_HOME", str(home))
             for v in launch["additionalJvmArguments"]]
    args += [f"-Dkdart.home={kdart}", f"-Dkdart.probe.fresh={str(opts.fresh).lower()}", "-Dkdart.offline=true", f"-Dkdart.probe.preview={str(opts.preview).lower()}",
             f"-Dkdart.probe.report={build / ('preview-' + tag)}", "-Xmx1850m", "-XX:ActiveProcessorCount=4", f"-Didea.home.path={home}",
             f"-Djava.awt.headless={str(not opts.gui).lower()}", f"-Dkdart.probe.gui={str(opts.gui).lower()}", "-Didea.is.integration.test=true",
             "-Dintellij.startup.wizard=false", "-Didea.no.platform.update=true",
             "-Didea.no.plugins.update=true", "-Didea.suppress.statistics.report=true",
             "-Djava.nio.file.spi.DefaultFileSystemProvider=com.intellij.platform.core.nio.fs.MultiRoutingFileSystemProvider"]
    args += [f"-Didea.{name}.path={box / name}" for name in ("config", "system", "plugins", "log")]
    args += ["-cp", os.pathsep.join(str(home / "lib" / f) for f in launch["bootClassPathJarNames"]),
             launch["mainClass"], "kdartProbe", str(sample)]
    def normal_build():
        root = kdart / "build/kernel/shelf/vm"
        return {str(p.relative_to(root)): (p.stat().st_mtime_ns, hashlib.sha256(p.read_bytes()).digest())
                for p in root.rglob("*") if p.is_file()}

    before = normal_build() if opts.shelf else None
    log = build / f"smoke-{tag}.log"
    with log.open("w") as out:
        result = subprocess.run(args, stdout=out, stderr=subprocess.STDOUT, timeout=300, cwd=box)
    if (box / "log/idea.log").exists():
        shutil.copyfile(box / "log/idea.log", build / f"smoke-{tag}-idea.log")
    marker = sample / "verified"
    if result.returncode or not marker.exists():
        print(log.read_text()[-2300:])
        raise SystemExit(f"{tag} failed ({result.returncode}), inspect {log}")
    if opts.shelf:
        if before != normal_build():
            raise AssertionError("IDE synchronization changed the ordinary shelf build")
        print("PASS IDE synchronization preserved ordinary Kernel outputs")
    print("PASS", tag, product["buildNumber"], marker.read_text())
