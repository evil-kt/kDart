"""Exercise inferred content against real Flutter SDK declarations, including invalid Kotlin overlays."""
import json
from pathlib import Path
import shutil
import subprocess
import sys
from tempfile import TemporaryDirectory

ROOT = Path(__file__).resolve().parents[1]
PROJECT = ROOT / "examples/imports"
CACHE = PROJECT / "build/kdart-kernel/flutter"


def main():
    if "--reuse" not in sys.argv:
        subprocess.run([sys.executable, ROOT / "kdart", "flutter", "test", PROJECT,
                        "--backend", "kernel", "--offline"], check=True)
    text = (PROJECT / "kotlin/App.kt").read_text()
    assert "node(" not in text
    assert text == (CACHE / "App.kt").read_text()
    checks = [
        ("Scaffold { appBar { LabelText(\"wrong\") } }", "PreferredSizeWidget"),
        ("Scaffold { appBar { AppBar { title { Text(\"wrong\") } }.padding(1) } }", "required slot type"),
        ("Scaffold { missing { stable } }", "UNRESOLVED_REFERENCE"),
        ("Scaffold { body { stable }; body { stable } }", "Duplicate content slot"),
        ("StoryTile { heading { stable } }", "Missing required content"),
        ("SafeArea { stable; stable }", "exactly one Widget"),
        ("Stack { stable.expanded() }", "expanded"),
        ("Row { stable.positionedFill() }", "positionedFill"),
        ("Row { SafeArea { stable.expanded() } }", "expanded"),
        ("Row { 1 }", "Widget expression"),
        ("Column { maybe }", "Widget expression"),
        ("Row { stable; maybe ?: stable }", None),
    ]
    launcher = ROOT / "build/install/kdart/bin" / ("kdart.bat" if sys.platform == "win32" else "kdart")
    with TemporaryDirectory(prefix="kdart-content-") as tmp:
        folder = Path(tmp).resolve()
        for name in ["kmr.json", "analyzer.json", "Main.kt"]:
            shutil.copy2(CACHE / name, folder / name)
        with subprocess.Popen([launcher, "--worker"], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                              stderr=subprocess.STDOUT, text=True) as compiler:
            try:
                for body, diagnostic in checks:
                    (folder / "App.kt").write_text(
                        text + "\nfun checkContent(stable: Widget, maybe: Widget?) = ui { " + body + " }\n")
                    for flags in ([], ["--kernel"]):
                        compiler.stdin.write(json.dumps([str(folder), *flags]) + "\n")
                        compiler.stdin.flush()
                        lines = []
                        for line in compiler.stdout:
                            if line.startswith("KDART_RESULT "):
                                status = int(line.split()[1])
                                break
                            lines.append(line)
                        else:
                            raise AssertionError("Compiler stopped: " + "".join(lines))
                        report = "".join(lines)
                        if diagnostic:
                            assert status != 0 and "App.kt:" in report and diagnostic in report, (body, flags, report)
                        else:
                            assert status == 0, (body, flags, report)
                    print("PASS", body, flush=True)
            finally:
                compiler.stdin.close()


if __name__ == "__main__":
    main()
