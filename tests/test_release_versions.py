"""Exercise release preparation against real local Git histories, without remotes."""

import json
import sys
from pathlib import Path

import pytest
import yaml

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
from release.artifacts import validate_selection
from release.changes import baseline, git
from release.prepare import HTTP, JAVA_FILES, RUST_API, prepare
from release.versions import (
    CHART,
    IMAGE_VERSIONS,
    ImageVersions,
    next_version,
    validate_chart,
)

OLD = "0.25.0"


def write(path, content):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(content)


def commit(root):
    git(root, "add", ".")
    git(
        root,
        "-c",
        "user.name=Test",
        "-c",
        "user.email=t@example.org",
        "commit",
        "-qm",
        "test",
        "--no-gpg-sign",
    )
    return git(root, "rev-parse", "HEAD")


def init(root):
    git(root, "init", "-q")
    return commit(root)


@pytest.fixture
def checkouts(tmp_path):
    platform = tmp_path / "platform"
    sources = {role: tmp_path / role for role in ("java", "rust", "functions", "sdks")}
    java, rust, catalog, sdks = sources.values()
    for path in JAVA_FILES:
        write(java / path, f"nanofaasCoreVersion={OLD}\n" if path.name == "gradle.properties" else OLD)
    write(rust / RUST_API, json.dumps({"info": {"version": OLD}}))
    write(rust / HTTP / "tests/openapi_routes.rs", OLD)
    write(rust / ".github/workflows/ci.yml", "java-sha: " + "1" * 40)
    write(rust / "scripts/verify-cli-api.py", 'JAVA_COMMIT = "' + "1" * 40 + '"')
    write(rust / "Cargo.toml", '[workspace.package]\nversion="0.1.0"\n')
    write(catalog / "catalog.yaml", '{"version": "0.1.0", "entries": {}}\n')
    write(sdks / "catalog.yaml", "version: 0.25.1\n")
    pins = {}
    for role, version in dict(java=OLD, rust="0.1.0", functions="0.1.0", sdks="0.25.1").items():
        pins[role] = dict(git=f"https://example.org/{role}", rev=init(sources[role]), version=version)
    bom = dict(version=OLD, sources=pins, profiles={}, pluginVersion="0.4.0")
    write(platform / "bom.yaml", yaml.safe_dump(bom))
    write(platform / "release/__init__.py", "")
    write(platform / CHART / "Chart.yaml", f'version: {OLD}\nappVersion: "{OLD}"\n')
    write(
        platform / CHART / "values.yaml",
        f"demos:\n  functions:\n  - image: ghcr.io/miciav/nanofaas/java-qr-code:v{OLD} # demo\n"
        "  - image: example.org/custom:latest\n",
    )
    init(platform)
    git(platform, "-c", "tag.gpgSign=false", "tag", "v" + OLD)
    return platform, sources


def test_preparation_preserves_unmodified_catalog_across_releases(checkouts):
    root, sources = checkouts
    java = sources["java"]
    initial = baseline(root)
    write(java / "platform/App.java", "code")
    commit(java)
    preview = prepare(root, sources)
    assert preview["changed"] == ["java"]
    assert preview["version"] == "0.26.0"
    assert preview["phase"] == "sources"
    assert len(preview["files"]) == len(JAVA_FILES)
    assert prepare(root, sources, apply=True) == preview
    assert all("0.26.0" in (java / path).read_text() for path in JAVA_FILES)
    sha = commit(java)
    plan = prepare(root, sources, apply=True)
    assert plan["phase"] == "platform"
    assert all(not name.endswith("values.yaml") for name in plan["files"])
    bom = yaml.safe_load((root / "bom.yaml").read_bytes())
    assert bom["sources"]["functions"] == initial.bom["sources"]["functions"]
    assert bom["sources"]["rust"] == initial.bom["sources"]["rust"]
    assert bom["sources"]["java"]["rev"] == sha
    assert bom["sources"]["java"]["version"] == "0.26.0"
    images = ImageVersions.read(root, "0.26.0")
    assert images == ImageVersions("0.26.0", OLD, OLD)
    validate_chart(root, "0.26.0", images)
    commit(root)
    assert prepare(root, sources, apply=True)["phase"] == "ready"
    git(root, "-c", "tag.gpgSign=false", "tag", "v0.26.0")
    write(root / "deploy/new.yaml", "change")
    commit(root)
    second = prepare(root, sources, "0.26.1", apply=True)
    assert second["changed"] == ["platform"]
    assert second["imageVersions"] == plan["imageVersions"]
    validate_chart(root, "0.26.1", images)


def test_catalog_only_release_keeps_its_own_version_series(checkouts):
    root, sources = checkouts
    catalog = sources["functions"]
    write(catalog / "functions/qr-code/go/main.go", "source")
    commit(catalog)
    before = baseline(root)
    plan = prepare(root, sources, "0.25.1", apply=True)
    assert plan["changed"] == ["functions"]
    assert plan["files"] == [str(catalog / "catalog.yaml")]
    assert json.loads((catalog / "catalog.yaml").read_bytes())["version"] == "0.1.1"
    commit(catalog)
    plan = prepare(root, sources, "0.25.1", apply=True)
    assert plan["phase"] == "platform"
    bom = yaml.safe_load((root / "bom.yaml").read_text())
    assert bom["sources"]["functions"]["version"] == "0.1.1"
    assert bom["sources"]["java"] == before.bom["sources"]["java"]
    assert ":v0.25.1 # demo" in (root / CHART / "values.yaml").read_text()
    assert "example.org/custom:latest" in (root / CHART / "values.yaml").read_text()
    validate_chart(root, "0.25.1", ImageVersions(OLD, "0.25.1", OLD))
    predicate = dict(version="v0.25.1", sources=bom["sources"], imageVersions=plan["imageVersions"])
    validate_selection(before, predicate)
    predicate["imageVersions"]["java"] = "0.25.1"
    with pytest.raises(ValueError, match="changed sources"):
        validate_selection(before, predicate)


def test_docs_tests_ci_and_reverted_edits_never_trigger_release(checkouts):
    root, sources = checkouts
    catalog = sources["functions"]
    for path in (
        "README.md",
        "docs/demo.yaml",
        "tests/inventory.json",
        "scripts/test-sources.py",
        "functions/qr-code/go/main_test.go",
        "functions/qr-code/java/src/test/Example.java",
        "functions/contract-tests/run.sh",
        "functions/bash/test_handler.sh",
        "handler.test.ts",
        ".github/workflows/build.yml",
    ):
        write(catalog / path, "edit")
    write(catalog / "code", "temporary")
    commit(catalog)
    (catalog / "code").unlink()
    commit(catalog)
    git(root, "-c", "tag.gpgSign=false", "tag", "v1.0.0-rc.2")
    plan = prepare(root, sources, apply=True)
    assert plan["changed"] == plan["files"] == []
    assert plan["phase"] == "unchanged" and plan["version"] == OLD
    assert not (root / IMAGE_VERSIONS).exists()


def test_rust_only_updates_compatibility_pins_without_republishing_java(checkouts):
    root, sources = checkouts
    rust = sources["rust"]
    write(rust / "src/main.rs", "change")
    commit(rust)
    assert prepare(root, sources, apply=True)["phase"] == "sources"
    assert git(sources["java"], "rev-parse", "HEAD") in (rust / "scripts/verify-cli-api.py").read_text()
    commit(rust)
    plan = prepare(root, sources, apply=True)
    assert plan["changed"] == ["rust"]
    assert set(plan["imageVersions"].values()) == {OLD}


@pytest.mark.parametrize("runtime", [True, False])
def test_watchdog_follows_its_runtime_only(checkouts, runtime):
    root, sources = checkouts
    sdks = sources["sdks"]
    write(sdks / ("runtimes/watchdog/main.go" if runtime else "sdks/java/App.java"), "change")
    sha = commit(sdks)
    bom = yaml.safe_load((root / "bom.yaml").read_bytes())
    bom["sources"]["sdks"]["rev"] = sha
    write(root / "bom.yaml", yaml.safe_dump(bom))
    commit(root)
    plan = prepare(root, sources, apply=True)
    assert plan["imageVersions"]["watchdog"] == ("0.26.0" if runtime else OLD)
    assert plan["imageVersions"]["functions"] == OLD


def test_no_partial_edits_on_dirty_or_inconsistent_source(checkouts):
    root, sources = checkouts
    java = sources["java"]
    write(java / "App.java", "code")
    write(java / JAVA_FILES[-1], "missing")
    with pytest.raises(ValueError, match="clean checkout"):
        prepare(root, sources, apply=True)
    commit(java)
    with pytest.raises(ValueError, match="occurrence"):
        prepare(root, sources, apply=True)
    assert not git(java, "status", "--porcelain")
    assert not git(root, "status", "--porcelain")


def test_version_and_manifest_guardrails(tmp_path):
    assert next_version("0.9.4", None) == "0.10.0"
    assert next_version(OLD, "1.0.0") == "1.0.0"
    for value in (OLD, "0.24.0", "0.26.0-rc1", "v0.26.0", "0.026.0"):
        with pytest.raises(ValueError):
            next_version(OLD, value)
    with pytest.raises(ValueError, match="Missing"):
        ImageVersions.read(tmp_path, "0.26.0")
    with pytest.raises(ValueError, match="Future"):
        ImageVersions.from_yaml(b"java: 1.0.0\nfunctions: 0.25.0\nwatchdog: 0.25.0", "0.26.0")


def test_ci_only_pin_from_sdk_adoption_preserves_catalog(checkouts):
    root, sources = checkouts
    catalog = sources["functions"]
    write(catalog / ".github/workflows/ci.yml", "maintenance")
    bom = baseline(root).bom
    bom["sources"]["functions"]["rev"] = commit(catalog)
    write(root / "bom.yaml", yaml.safe_dump(bom))
    commit(root)
    assert prepare(root, sources)["phase"] == "unchanged"
    with pytest.raises(ValueError, match="Supply --functions"):
        prepare(root, {})


def test_prepare_workflow_is_read_only_until_pull_requests_are_requested():
    workflow = yaml.safe_load((ROOT / ".github/workflows/release-prepare.yml").read_bytes())
    inputs = workflow[True]["workflow_dispatch"]["inputs"]
    assert inputs["version"]["required"] is False
    assert inputs["open_prs"]["default"] is False
    job = workflow["jobs"]["prepare"]
    assert "refs/heads/main" in job["if"]
    assert workflow["permissions"] == {"contents": "read"}
    steps = job["steps"]
    repos = {
        step["with"]["path"]: step["with"]
        for step in steps
        if step.get("uses", "").startswith("actions/checkout@")
    }
    assert set(repos) == {"platform", "java", "rust", "functions", "sdks"}
    assert all(r["fetch-depth"] == 0 and not r["persist-credentials"] for r in repos.values())
    assert "secrets." not in str(steps[:-1])
    assert "inputs.open_prs" in steps[-1]["if"]
    assert "--force" not in steps[-1]["run"]
    assert "git tag" not in str(steps)
