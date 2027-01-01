"""Prepare source versions before pinning their merged commits in the platform."""

import json
import re
from dataclasses import asdict
from pathlib import Path

import tomllib
import yaml

from .changes import baseline, changed_inputs
from .edits import Edits
from .versions import (
    BUMPS,
    CHART,
    IMAGE_VERSIONS,
    bump,
    demo_updates,
    next_version,
    version_number,
)

HTTP = Path("platform/control-plane/core/http")
COMMANDS = Path("src/test/java/it/unimib/datai/nanofaas/cli/commands")
JAVA_FILES = (
    Path("gradle.properties"),
    Path("clients/cli") / COMMANDS / "RootCommandTest.java",
    HTTP / "cli" / COMMANDS / "controlplane/ControlPlaneCommandTest.java",
    HTTP / "api/openapi/core.yaml",
    Path("platform/modules/build-metadata/README.md"),
)
RUST_API = HTTP / "api/openapi/core.json"


def prepare_java(edits, root, previous, version):
    (current,) = re.findall(r"^nanofaasCoreVersion=(\S+)$", (root / "gradle.properties").read_text(), re.M)
    if current not in (previous, version):
        raise ValueError(f"Unexpected Java version {current}")
    for path in JAVA_FILES:
        edits.replace(root / path, current, version)


def prepare_rust(edits, root, java_version, java_sha):
    """Align the CLI contract only when releasing new Rust code."""
    previous = json.loads((root / RUST_API).read_bytes())["info"]["version"]
    if version_number(previous) > version_number(java_version):
        raise ValueError("Rust API version is ahead of Java")
    for path in (RUST_API, HTTP / "tests/openapi_routes.rs"):
        edits.replace(root / path, previous, java_version)
    script = root / "scripts/verify-cli-api.py"
    (pin,) = re.findall(r'^JAVA_COMMIT = "([a-f0-9]{40})"$', script.read_text(), re.M)
    edits.replace(script, pin, java_sha)
    edits.replace(root / ".github/workflows/ci.yml", f"java-sha: {pin}", f"java-sha: {java_sha}")
    return tomllib.loads((root / "Cargo.toml").read_text())["workspace"]["package"]["version"]


def prepare_catalog(edits, root, previous, part):
    path = root / "catalog.yaml"
    current = yaml.safe_load(path.read_bytes())["version"]
    if current == previous:
        current = bump(previous, part)
        edits.yaml(path, {("version",): current})
    return next_version(previous, current)


def prepare_sources(edits, base, sources, changed, revisions, version):
    pins = base.bom["sources"]
    versions = {role: pin["version"] for role, pin in pins.items()}
    if "java" in changed:
        prepare_java(edits, sources["java"], versions["java"], version)
        versions["java"] = version
    if "functions" in changed:
        # The catalog has its own version series, independent of the public image tags.
        old, new = version_number(base.version), version_number(version)
        part = next(name for name, a, b in zip(BUMPS, old, new, strict=True) if a != b)
        versions["functions"] = prepare_catalog(edits, sources["functions"], versions["functions"], part)
    if "sdks" in changed:
        versions["sdks"] = yaml.safe_load((sources["sdks"] / "catalog.yaml").read_bytes())["version"]
    # A CLI pin must point at a real commit, never at an uncommitted Java edit.
    if "rust" in changed and not edits.files:
        versions["rust"] = prepare_rust(edits, sources["rust"], versions["java"], revisions["java"])
    return versions


def prepare_platform(edits, root, version, images, revisions, versions):
    fields = {("version",): version}
    for role, sha in revisions.items():
        fields["sources", role, "rev"] = sha
        fields["sources", role, "version"] = versions[role]
    edits.yaml(root / "bom.yaml", fields)
    edits.put(root / IMAGE_VERSIONS, yaml.safe_dump(asdict(images), sort_keys=False))
    edits.yaml(root / CHART / "Chart.yaml", {("version",): version, ("appVersion",): images.java})
    if updates := demo_updates(root, images):
        edits.yaml(root / CHART / "values.yaml", updates)


def prepare(root: Path, sources: dict[str, Path], version: str | None = None, *, apply=False):
    root = root.resolve()
    sources = {role: path.resolve() for role, path in sources.items()}
    base = baseline(root)
    bom = yaml.safe_load((root / "bom.yaml").read_bytes())
    candidate = next_version(base.version, version)
    if bom["version"] not in (base.version, candidate):
        raise ValueError(f"Platform already prepared for {bom['version']}")
    revisions, changed = changed_inputs(root, base, bom, sources)
    images = base.images.advance(changed, candidate)
    edits = Edits()
    phase = "unchanged"
    if changed:
        versions = prepare_sources(edits, base, sources, changed, revisions, candidate)
        if "sdks" in changed and versions["sdks"] != bom["sources"]["sdks"]["version"]:
            raise ValueError("SDK version differs from the adopted BOM pin")
        if edits.files:
            phase = "sources"
        else:
            prepare_platform(edits, root, candidate, images, revisions, versions)
            phase = "platform" if edits.files else "ready"
    if apply:
        edits.apply()
    return dict(
        previous=base.version,
        version=candidate if changed else base.version,
        phase=phase,
        changed=sorted(changed),
        imageVersions=asdict(images),
        files=[str(path) for path in edits.files],
    )
