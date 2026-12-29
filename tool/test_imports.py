"""Transparent imports through the real analyzer, K2 and Kernel linker. Run from kDart."""
import json
from pathlib import Path
import shutil
import subprocess
import sys
from tempfile import TemporaryDirectory

ROOT = Path(__file__).resolve().parents[1]


def main():
    with TemporaryDirectory(prefix="kdart-imports-") as tmp:
        project = Path(tmp).resolve() / "app"
        shutil.copytree(ROOT / "examples/transparent-vm", project,
                        ignore=shutil.ignore_patterns(".dart_tool", "build", ".idea"))
        name = "imports_" + project.parent.name.split("-")[-1].replace("_", "x")
        config = project / "kdart.json"
        config.write_text(json.dumps({**json.loads(config.read_bytes()), "name": name}))
        output = ROOT / "build/kernel" / name
        source = project / "Main.kt"
        original = source.read_text()
        flags = [str(project), "--offline", "--backend", "kernel", "--incremental", "--timings"]

        def build(mode="check", invalid=None):
            result = subprocess.run([sys.executable, ROOT / "kdart", mode, *flags], cwd=ROOT, text=True,
                                    stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=150)
            if invalid is not None:
                assert result.returncode and invalid in result.stdout, result.stdout
                return
            assert not result.returncode, result.stdout
            if mode == "run":
                assert "试读 湖心邮局\n空 湖心邮局\n4" in result.stdout, result.stdout
            return next(json.loads(line[12:]) for line in result.stdout.splitlines() if line.startswith("KDART_STATS "))

        try:
            assert not build("run")["analyzerHit"]
            module = output / "vm/module.dill"
            baseline = module.read_bytes()
            source.write_text(original.replace("findBook(7)", 'findBook("7")'))
            build(invalid="ARGUMENT_TYPE_MISMATCH")
            assert module.read_bytes() == baseline
            source.write_text(original.replace("import dart.math.max", "import dart.math.min as max"))
            changed = build()
            assert not changed["analyzerHit"], changed
            source.write_text(original.replace("import dart.math.max", "import dart.math.min as max")
                              .replace("findBook(7)", "findBook(8)"))
            warm = build()
            assert warm["analyzerHit"], warm
            source.write_text(original.replace("import dart.math.max", "import dart.math.missing as max"))
            build(invalid="does not export missing")
            source.write_text(original)
            model = project / "lib/book.dart"
            model.write_text(model.read_text().replace("lookup(int id)", "lookup(String id)").replace("id == 7", "id == '7'"))
            build(invalid="ARGUMENT_TYPE_MISMATCH")
            print("PASS aliases, generic inheritance, error recovery, default vs null, imports and transitive invalidation")
        finally:
            shutil.rmtree(output, ignore_errors=True)


if __name__ == "__main__":
    main()
