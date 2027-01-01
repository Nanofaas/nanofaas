"""Version preparation touches only the platform and control-plane release fields."""

import json
import shutil
import sys
from pathlib import Path

import pytest
import yaml

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
from release import versions


def setup_sources(tmp_path, monkeypatch):
    platform, java, rust = [tmp_path / name for name in ("platform", "java", "rust")]
    shutil.copytree(ROOT / versions.CHART, platform / versions.CHART)
    shutil.copyfile(ROOT / "bom.yaml", platform / "bom.yaml")
    previous = yaml.safe_load((platform / "bom.yaml").read_text())["version"]
    major, minor, _ = versions.version_number(previous)
    version = f"{major}.{minor + 1}.0"
    files = {
        java / "gradle.properties": f"nanofaasCoreVersion={previous}\n",
        java / "clients/cli" / versions.COMMANDS / "RootCommandTest.java": previous,
        java
        / versions.HTTP
        / "cli"
        / versions.COMMANDS
        / "controlplane/ControlPlaneCommandTest.java": previous,
        java / versions.HTTP / "api/openapi/core.yaml": previous,
        java / "platform/modules/build-metadata/README.md": previous,
        rust / versions.RUST_API: json.dumps({"info": {"version": previous}}),
        rust / versions.HTTP / "tests/openapi_routes.rs": previous,
        rust / ".github/workflows/ci.yml": "java-sha: " + "1" * 40,
        rust / "scripts/verify-cli-api.py": 'JAVA_COMMIT = "' + "1" * 40 + '"',
    }
    for path, content in files.items():
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(content)
    monkeypatch.setattr(
        versions, "clean_head", {java: "a" * 40, rust: "b" * 40, platform: "c" * 40}.__getitem__
    )
    return version, java, rust, platform


def test_preparation_follows_source_ownership(tmp_path, monkeypatch):
    version, java, rust, platform = setup_sources(tmp_path, monkeypatch)
    before = yaml.safe_load((platform / "bom.yaml").read_text())
    with pytest.raises(ValueError, match="Java version"):
        versions.prepare("rust", rust, version, java)
    assert len(versions.prepare("java", java, version)) == 5
    with pytest.raises(ValueError, match="commit Rust"):
        versions.prepare("platform", platform, version, java, rust)
    assert len(versions.prepare("rust", rust, version, java)) == 4
    assert len(versions.prepare("platform", platform, version, java, rust)) == 3
    after = yaml.safe_load((platform / "bom.yaml").read_text())
    before["version"] = version
    before["sources"]["java"].update(version=version, rev="a" * 40)
    before["sources"]["rust"]["rev"] = "b" * 40
    assert before == after
    chart = yaml.safe_load((platform / versions.CHART / "Chart.yaml").read_text())
    assert chart["appVersion"] == chart["version"] == version
    assert (platform / versions.CHART / "values.yaml").read_text().count(":v" + version) == 10


def test_preparation_rejects_drift_without_partial_writes(tmp_path, monkeypatch):
    version, java, *_ = setup_sources(tmp_path, monkeypatch)
    before = versions.java_version(java)
    with pytest.raises(ValueError, match="newer"):
        versions.prepare("java", java, before)
    (java / "platform/modules/build-metadata/README.md").write_text("missing")
    with pytest.raises(ValueError, match="occurrences"):
        versions.prepare("java", java, version)
    assert versions.java_version(java) == before
