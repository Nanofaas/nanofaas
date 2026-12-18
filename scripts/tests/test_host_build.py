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
    command = [root / "gradlew", "-g", tmp_path / "home", "--offline", "--console=plain", "help"]
    run = subprocess.run(command, cwd=tmp_path, text=True, capture_output=True)
    assert run.returncode != 0
    assert "supply a pinned SDK checkout" in run.stderr
    assert not (tmp_path / ".nanofaas/sdk").exists()
    run = subprocess.run([*command, "-PnanofaasProtocolSdkDir=.",
                          "-PnanofaasProtocolSdkRevision=" + "a" * 40],
                         cwd=tmp_path, text=True, capture_output=True)
    assert run.returncode != 0
    assert "Expected a clean SDK checkout" in run.stderr


def test_default_sdk_reused_outside_verified_host(tmp_path, monkeypatch):
    root = Path(__file__).resolve().parents[2]
    sdk, host = tmp_path / "origin", tmp_path / "host"
    sdk.mkdir()
    host.mkdir()

    def git(directory, *args):
        return subprocess.check_output(["git", *args], cwd=directory, text=True).strip()

    git(sdk, "init", "-q")
    (sdk / ".gitignore").write_text(".gradle/\n")
    (sdk / "catalog.yaml").write_text('{"schemaVersion":1,"version":"1.0.0"}')
    (sdk / "settings.gradle").write_text("rootProject.name = 'test-sdk'")
    git(sdk, "add", ".")
    git(sdk, "-c", "user.name=Test", "-c", "user.email=test@example.org",
        "commit", "-qm", "SDK")
    git(sdk, "tag", "v1.0.0")
    revision = git(sdk, "rev-parse", "HEAD")
    monkeypatch.setenv("GIT_CONFIG_COUNT", "1")
    monkeypatch.setenv("GIT_CONFIG_KEY_0", f"url.{sdk.as_uri()}.insteadOf")
    monkeypatch.setenv("GIT_CONFIG_VALUE_0", "https://github.com/Nanofaas/nanofaas-sdks.git")
    for prop in ("Dir", "Revision"):
        monkeypatch.delenv("ORG_GRADLE_PROJECT_nanofaasProtocolSdk" + prop, raising=False)
    shutil.copy(root / "gradle/protocol-sdk.gradle", host)
    (host / "settings.gradle").write_text("apply from: 'protocol-sdk.gradle'")
    (host / "gradle.properties").write_text(
        f"nanofaasSdkVersion=1.0.0\nnanofaasSdkCommit={revision}\n")
    (host / "build.gradle").write_text(
        "println 'SDK_PATH=' + gradle.includedBuilds.first().projectDir")
    command = [root / "gradlew", "-g", tmp_path / "home", "-q", "help"]
    output = subprocess.check_output(command, cwd=host, text=True)
    checkout = Path(next(line[9:] for line in output.splitlines() if line.startswith("SDK_PATH=")))
    assert not checkout.resolve().is_relative_to(host.resolve())
    assert git(checkout, "rev-parse", "HEAD") == revision
    command.append("--offline")
    assert f"SDK_PATH={checkout}" in subprocess.check_output(command, cwd=host, text=True)
    (checkout / "unexpected").touch()
    run = subprocess.run(command, cwd=host, text=True, capture_output=True)
    assert run.returncode != 0 and "Expected a clean SDK checkout" in run.stderr
    git(checkout, "add", "unexpected")
    git(checkout, "-c", "user.name=Test", "-c", "user.email=test@example.org",
        "commit", "-qm", "Different revision")
    run = subprocess.run(command, cwd=host, text=True, capture_output=True)
    assert run.returncode != 0 and "Expected a clean SDK checkout" in run.stderr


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
