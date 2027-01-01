"""Prepare one clean checkout at a time, in Java -> Rust -> platform order."""

import json
import re
import subprocess
from pathlib import Path

import yaml

CHART = Path("deploy/helm/nanofaas")
HTTP = Path("platform/control-plane/core/http")
COMMANDS = Path("src/test/java/it/unimib/datai/nanofaas/cli/commands")
JAVA_PROPERTIES = Path("gradle.properties")
RUST_API = HTTP / "api/openapi/core.json"


def version_number(value):
    if not re.fullmatch(r"(?:0|[1-9][0-9]*)(?:\.(?:0|[1-9][0-9]*)){2}", value):
        raise ValueError(f"Expected a stable version, got {value!r}")
    return tuple(map(int, value.split(".")))


def clean_head(root):
    def git(*args):
        return subprocess.check_output(["git", *args], cwd=root, text=True).strip()

    if Path(git("rev-parse", "--show-toplevel")).resolve() != root.resolve() or git("status", "--porcelain"):
        raise ValueError(f"Expected a clean checkout at {root}")
    return git("rev-parse", "HEAD")


def java_version(root):
    (version,) = re.findall(r"^nanofaasCoreVersion=(\S+)$", (root / JAVA_PROPERTIES).read_text(), re.M)
    return version


def rust_version(root):
    return json.loads((root / RUST_API).read_bytes())["info"]["version"]


def rust_java_pin(root):
    (pin,) = re.findall(
        r'^JAVA_COMMIT = "([a-f0-9]{40})"$', (root / "scripts/verify-cli-api.py").read_text(), re.M
    )
    if f"java-sha: {pin}" not in (root / ".github/workflows/ci.yml").read_text():
        raise ValueError("Rust CLI and CI pins disagree")
    return pin


def prepare(target, root, version, java=None, rust=None):
    target_version = version_number(version)
    clean_head(root)
    changes = {}

    def edit(path, old, new, count=1):
        path = root / path
        if path.resolve() != root.resolve() / path.relative_to(root):
            raise ValueError(f"Unexpected path {path}")
        original, current = changes.get(path, (None, None))
        if original is None:
            current = original = path.read_text()
        pattern = re.escape(old)
        if old[0].isdigit() and "." in old:
            pattern = rf"(?<![\d.]){pattern}(?![\d.])"
        updated, found = re.subn(pattern, new, current)
        if found != count:
            raise ValueError(f"Expected {count} occurrences of {old} in {path}")
        changes[path] = original, updated

    if target == "java":
        previous = java_version(root)
        for path in (
            JAVA_PROPERTIES,
            Path("clients/cli") / COMMANDS / "RootCommandTest.java",
            HTTP / "cli" / COMMANDS / "controlplane/ControlPlaneCommandTest.java",
            HTTP / "api/openapi/core.yaml",
            Path("platform/modules/build-metadata/README.md"),
        ):
            edit(path, previous, version)
    else:
        java_sha = clean_head(java)
        if java_version(java) != version:
            raise ValueError("Prepare and commit the Java version first")
        if target == "rust":
            previous = rust_version(root)
            edit(RUST_API, previous, version)
            edit(HTTP / "tests/openapi_routes.rs", previous, version)
            pin = rust_java_pin(root)
            edit("scripts/verify-cli-api.py", pin, java_sha)
            edit(".github/workflows/ci.yml", pin, java_sha)
        elif target == "platform":
            rust_sha = clean_head(rust)
            if rust_version(rust) != version or rust_java_pin(rust) != java_sha:
                raise ValueError("Prepare and commit Rust against the selected Java commit first")
            bom = yaml.safe_load((root / "bom.yaml").read_bytes())
            previous = bom["version"]
            sources = bom["sources"]
            if sources["java"]["version"] != previous:
                raise ValueError("Platform and Java versions disagree")
            java_pin = sources["java"]["rev"]
            edit("bom.yaml", sources["rust"]["rev"], rust_sha)
            edit(
                "bom.yaml",
                f"rev: '{java_pin}'\n    version: {previous}",
                f"rev: '{java_sha}'\n    version: {version}",
            )
            edit("bom.yaml", f"\nversion: {previous}\n", f"\nversion: {version}\n")
            edit(CHART / "Chart.yaml", previous, version, 2)
            edit(CHART / "values.yaml", f":v{previous}", f":v{version}", 10)
        else:
            raise ValueError(target)
    if target_version <= version_number(previous):
        raise ValueError(f"Expected a newer version than {previous}")
    written = []
    try:
        for path, (_, updated) in changes.items():
            written.append(path)
            path.write_text(updated)
    except OSError:
        for path in written:
            path.write_text(changes[path][0])
        raise
    return list(changes)
