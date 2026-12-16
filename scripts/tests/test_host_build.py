"""Check the real Gradle task graph without building the catalog."""
from pathlib import Path
import subprocess


def test_core_build_isolated():
    root = Path(__file__).resolve().parents[2]
    graph = subprocess.check_output(
        ["./gradlew", "--console=plain", "--dry-run", ":control-plane:test",
         "-Precipe=recipes/cli-core.yaml"], cwd=root, text=True)
    tasks = {line.split()[0] for line in graph.splitlines() if line.startswith(":")}
    assert {":control-plane:test", ":control-plane:bootJar"} <= tasks
    assert not {task for task in tasks if task.startswith((":functions:", ":services:", ":sdks:"))}
