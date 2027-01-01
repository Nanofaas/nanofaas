"""Compare pinned inputs with the latest stable platform tag, including merged work."""

import re
import subprocess
from dataclasses import dataclass
from pathlib import Path

import yaml

from .versions import (
    FIRST_RELEASE,
    IMAGE_VERSIONS,
    VERSION,
    ImageVersions,
    version_number,
)


def git(root: Path, *args: str) -> str:
    return subprocess.check_output(["git", "-C", root, *args], text=True, timeout=60).strip()


def clean_head(root: Path) -> str:
    if Path(git(root, "rev-parse", "--show-toplevel")).resolve() != root or git(
        root, "status", "--porcelain"
    ):
        raise ValueError(f"Expected a clean checkout at {root}")
    return git(root, "rev-parse", "HEAD")


@dataclass(frozen=True)
class Baseline:
    version: str
    bom: dict
    images: ImageVersions

    @property
    def tag(self):
        return "v" + self.version


def baseline(root: Path, revision="HEAD") -> Baseline:
    """Ignore prereleases and tags on unrelated branches. Never guess a missing base."""
    tags = git(root, "tag", "--merged", revision, "--list", "v*").splitlines()
    stable = [tag[1:] for tag in tags if VERSION.fullmatch(tag[1:])]
    if not stable:
        raise ValueError("No previous stable release found. Fetch the platform history and tags.")
    version = max(stable, key=version_number)
    prefix = f"refs/tags/v{version}:"
    bom = yaml.safe_load(git(root, "show", prefix + "bom.yaml"))
    if bom["version"] != version:
        raise ValueError("The previous tag and BOM disagree")
    raw = None if version == FIRST_RELEASE else git(root, "show", prefix + str(IMAGE_VERSIONS)).encode()
    return Baseline(version, bom, ImageVersions.from_yaml(raw, version))


def relevant(path: str) -> bool:
    parts = Path(path).parts
    ignored = {
        ".github",
        "ci",
        "docs",
        "doc",
        "test",
        "tests",
        "contract-tests",
        "test-data",
        "integrationTest",
        "testFixtures",
        "__tests__",
    }
    name = parts[-1]
    return not (
        ignored.intersection(parts[:-1])
        or name in {"pytest.ini", ".gitlab-ci.yml", ".gitignore", "LICENSE"}
        or name.startswith(("test_", "test-"))
        or name.endswith((".md", ".rst", ".adoc", "_test.go", "_test.py", "Test.java"))
        or re.search(r"\.(spec|test)\.[jt]sx?$", name)
    )


def changed_files(root: Path, previous: str, current: str) -> set[str]:
    if previous == current:
        return set()
    git(root, "merge-base", "--is-ancestor", previous, current)
    paths = git(root, "diff", "--no-renames", "--name-only", "-z", previous, current).split("\0")
    return {path for path in paths if path and relevant(path)}


def changed_inputs(root: Path, base: Baseline, bom: dict, sources: dict[str, Path]):
    """Return candidate source commits and the owners of changed release inputs."""
    head = clean_head(root)
    platform = changed_files(root, base.tag, head)
    changed = set()
    if any(
        p.startswith(("deploy/", "recipes/", "gradle/"))
        or p in {"build.gradle", "settings.gradle", "gradle.properties"}
        for p in platform
    ):
        changed.add("platform")

    if bom["pluginVersion"] != base.bom["pluginVersion"] or bom["profiles"] != base.bom["profiles"]:
        changed.add("platform")
    if set(bom["sources"]) != set(base.bom["sources"]):
        raise ValueError("Unexpected sources in the platform BOM")
    revisions = {}
    for role, pin in bom["sources"].items():
        old = base.bom["sources"][role]
        if pin["git"] != old["git"] or not re.fullmatch("[0-9a-f]{40}", pin["rev"]):
            raise ValueError(f"Unexpected {role} source identity")
        checkout = sources.get(role)
        if checkout is None:
            if pin != old:
                raise ValueError(f"Supply --{role} to compare the changed BOM pin")
            revisions[role] = old["rev"]
            continue
        revision = clean_head(checkout)
        if role == "sdks" and revision != pin["rev"]:
            raise ValueError("Use the SDK checkout pinned in bom.yaml")
        if pin["rev"] != old["rev"]:
            git(checkout, "merge-base", "--is-ancestor", pin["rev"], revision)
        paths = changed_files(checkout, old["rev"], revision)
        if not paths:
            # SDK adoption may already have pinned a CI-only change in the BOM.
            if pin["version"] != old["version"]:
                raise ValueError(f"{role} version changed without a release input change")
            revisions[role] = pin["rev"]
            continue
        revisions[role] = revision
        changed.add(role)
        if role == "sdks" and any(p.startswith("runtimes/watchdog/") for p in paths):
            changed.add("watchdog")
    return revisions, changed
