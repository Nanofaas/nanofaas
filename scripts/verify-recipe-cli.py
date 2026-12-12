"""Check the packaged recipe CLIs against the module sources and the distribution reports."""
import io
import json
import subprocess
import tempfile
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
# Exercise every public API module in at least one recipe, and omit it in another.
RECIPES = {
    "cli-core": set(),
    "cli-admin": {"async-queue", "sync-queue", "runtime-config"},
    "cli-offload": {"build-metadata", "forecasting", "offload", "p2p-discovery"},
}


def verify_cli_archive(name, selected, modules):
    directory = ROOT / "build/recipe-cli" / name
    report = json.loads((directory / "distribution.json").read_text())
    assert set(report["modules"]).intersection(modules) == selected, report["modules"]
    [component] = report["components"]
    assert component["kind"] == "cli"
    with zipfile.ZipFile(directory / component["artifact"]) as archive:
        [jar] = [entry for entry in archive.namelist() if "/lib/nanofaas-cli-" in entry and entry.endswith(".jar")]
        with zipfile.ZipFile(io.BytesIO(archive.read(jar))) as cli:
            entries = set(cli.namelist())
            for module, folder in modules.items():
                java = folder / "cli/src/main/java"
                sources = list(java.rglob("*.java"))
                assert sources, folder
                for source in sources:
                    resource = source.relative_to(java).with_suffix(".class").as_posix()
                    assert (resource in entries) == (module in selected), (name, resource)
        with tempfile.TemporaryDirectory() as temp:
            archive.extractall(temp)
            # Python's ZipFile.extractall drops the Unix executable bits.
            for member in archive.infolist():
                if "/bin/" in member.filename and not member.is_dir():
                    (Path(temp) / member.filename).chmod((member.external_attr >> 16) & 0o777)
            [launcher] = Path(temp).glob("*/bin/nanofaas")
            result = subprocess.run([launcher, "--help"], capture_output=True, text=True, timeout=30)
            assert result.returncode == 0, result.stderr
            assert "invoke" in result.stdout, result.stdout
    print(f"{name} verified ({component['sizeBytes']} bytes)")


if __name__ == "__main__":
    modules = {}
    for fragment in (ROOT / "platform/modules").rglob("openapi.yaml"):
        folder = fragment.parent
        if not (folder / "module.properties").is_file():
            continue
        module = next(line.split("=", 1)[1].strip() for line in (folder / "module.properties").read_text().splitlines()
                      if line.startswith("id="))
        assert (folder / "cli.properties").is_file(), folder
        assert any((folder / "cli/src/test/java").rglob("*Test.java")), folder
        modules[module] = folder
    assert set(modules) == set.union(*RECIPES.values()), modules
    for name, selected in RECIPES.items():
        verify_cli_archive(name, selected, modules)
