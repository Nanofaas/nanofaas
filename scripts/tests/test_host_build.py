"""Check the real Gradle task graph without building the catalog."""
from pathlib import Path
import shutil
import subprocess


def test_core_build_isolated():
    root = Path(__file__).resolve().parents[2]
    graph = subprocess.check_output(
        ["./gradlew", "--console=plain", "--dry-run", ":control-plane:test",
         "-Precipe=recipes/cli-core.yaml"], cwd=root, text=True)
    tasks = {line.split()[0] for line in graph.splitlines() if line.startswith(":")}
    assert {":control-plane:test", ":control-plane:bootJar"} <= tasks
    assert not {task for task in tasks if task.startswith((":functions:", ":services:", ":sdks:"))}


def test_standalone_projects_do_not_register_bundled_catalogs():
    root = Path(__file__).resolve().parents[2]
    projects = subprocess.check_output(
        ["./gradlew", "--console=plain", "projects"], cwd=root, text=True)
    assert "Project ':control-plane'" in projects
    assert "Project ':nanofaas-cli'" in projects
    for path in ("functions", "sdks", "services", "invocation-api", "handler-api", "logging-runtime"):
        assert f"Project ':{path}'" not in projects


def test_java_host_rejects_an_incomplete_sdk_override():
    root = Path(__file__).resolve().parents[2]
    for prop in ("-PnanofaasProtocolSdkDir=.", "-PnanofaasProtocolSdkRevision=" + "a" * 40):
        run = subprocess.run(["./gradlew", "--offline", "--console=plain", prop, "help"],
                             cwd=root, text=True, capture_output=True)
        assert run.returncode != 0
        assert "nanofaasProtocolSdkDir and a full nanofaasProtocolSdkRevision" in run.stderr


def test_offline_sdk(tmp_path):
    root = Path(__file__).resolve().parents[2]
    shutil.copy(root / "gradle.properties", tmp_path)
    shutil.copy(root / "gradle/protocol-sdk.gradle", tmp_path)
    (tmp_path / "settings.gradle").write_text("apply from: 'protocol-sdk.gradle'\n")
    command = [root / "gradlew", "--offline", "--console=plain", "help"]
    run = subprocess.run(command, cwd=tmp_path, text=True, capture_output=True)
    assert run.returncode != 0
    assert "supply a pinned SDK checkout" in run.stderr
    assert not (tmp_path / ".nanofaas/sdk").exists()
    run = subprocess.run([*command, "-PnanofaasProtocolSdkDir=.",
                          "-PnanofaasProtocolSdkRevision=" + "a" * 40],
                         cwd=tmp_path, text=True, capture_output=True)
    assert run.returncode != 0
    assert "Expected a clean SDK checkout" in run.stderr


def test_one_shot_recipes_only_select_the_java_host():
    root = Path(__file__).resolve().parents[2]
    for mode in ("jvm", "native"):
        graph = subprocess.check_output(
            ["./gradlew", "--console=plain", "--dry-run", "-PnanofaasRole=java",
             f"-Precipe=recipes/one-shot-local-{mode}.yaml", ":control-plane-modules:offload:oneShotE2e"],
            cwd=root, text=True)
        tasks = {line.split()[0] for line in graph.splitlines() if line.startswith(":")}
        assert {":control-plane:bootJar", ":control-plane-modules:offload:oneShotE2e"} <= tasks
        assert not any(task.startswith(":functions:") for task in tasks)
