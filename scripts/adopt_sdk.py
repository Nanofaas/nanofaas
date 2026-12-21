"""Preview one SDK rollout step, or apply it to the last checkout only."""
import argparse
import difflib
from pathlib import Path
import re
import subprocess
import sys

import yaml

from pinned_sources import verify_checkout, verify_sdk_version


NAMES = {"sdks": "nanofaas-sdks", "functions": "nanofaas-functions",
         "java": "nanofaas-control-plane-java", "rust": "nanofaas-control-plane-rust",
         "platform": "nanofaas", "nanolab": "nanolab"}
URLS = {role: f"https://github.com/Nanofaas/{name}" for role, name in NAMES.items()}
SHA = r"[0-9a-f]{40}"
VERSION = r"\d+\.\d+\.\d+"


def git(root, *args):
    return subprocess.check_output(["git", "-C", root, *args], text=True, timeout=60).strip()


def verify_sources(paths, version):
    """Match both public lightweight tags and each checkout to published commits."""
    if not re.fullmatch(VERSION, version):
        raise ValueError("Expected an SDK version X.Y.Z")
    revisions = {}
    for role, root in paths.items():
        url = URLS[role]
        if (git(root, "rev-parse", "--show-toplevel") != str(root)
                or git(root, "config", "--get", "remote.origin.url").removesuffix(".git") != url):
            raise ValueError(f"{root} must be a checkout of {url}")
        refs = ["refs/heads/main"]
        if role == "sdks":
            refs = [f"refs/tags/v{version}", f"refs/tags/sdks/go/v{version}"]
        lines = git(root, "ls-remote", "--refs", url, *refs).splitlines()
        matches = {ref: sha for sha, ref in map(str.split, lines)}
        if set(matches) != set(refs) or len(set(matches.values())) != 1:
            raise ValueError(f"{role}: missing or inconsistent branch/tag references")
        revisions[role] = matches[refs[0]]
        verify_checkout(root, {"rev": revisions[role]})
    verify_sdk_version(paths["sdks"], {"version": version})
    return revisions


def check_catalog_pin(root, sdk):
    if git(root, "ls-tree", "HEAD", ".nanofaas/sdk") != f"160000 commit {sdk['rev']}\t.nanofaas/sdk":
        raise ValueError("Catalog gitlink does not match SDK release")
    manifests = git(root, "ls-files", "functions/*/*/deploy.yaml", "services/*/*/deploy.yaml")
    if not manifests:
        raise ValueError("No catalog deployments")
    for path in manifests.splitlines():
        if yaml.safe_load((root / path).read_text())["sdkSource"] != sdk:
            raise ValueError(f"Wrong SDK in {path}")


def stage_updates(role, root, revisions, version):
    edits = {}

    def patch_pin(name, prefix, pattern, value, suffix=""):
        path = root / name
        if path.resolve() != path or path.stat().st_nlink != 1:
            raise ValueError(f"Refusing linked file {path}")
        original = edits.get(path, path.read_text())
        regex = f"({prefix}){pattern}({suffix})"
        updated, count = re.subn(regex, lambda m: m[1] + value + m[2], original, flags=re.M)
        if count != 1:
            raise ValueError(f"Expected exactly one pin in {name}")
        edits[path] = updated

    if role == "java":
        patch_pin("gradle.properties", "^nanofaasSdkVersion=", VERSION, version, "$")
        patch_pin("gradle.properties", "^nanofaasSdkCommit=", SHA, revisions["sdks"], "$")
        patch_pin("docs/one-shot.md", r'^git -C "\$catalog" checkout --detach ', SHA, revisions["functions"], "$")
    if role in ("java", "rust"):
        workflow = "gitops.yml" if role == "java" else "ci.yml"
        patch_pin(f".github/workflows/{workflow}", r"^ *repository: Nanofaas/nanofaas-functions\n *ref: '",
                  SHA, revisions["functions"], "'$")
    elif role == "platform":
        for key in ("functions", "java", "rust", "sdks"):
            prefix = rf"^  {key}:\n    git: {re.escape(URLS[key])}\n    rev: '"
            patch_pin("bom.yaml", prefix, SHA, revisions[key], "'$")
            if key == "sdks":
                patch_pin("bom.yaml", prefix + SHA + r"'\n    version: ", VERSION, version, "$")
        pins = yaml.safe_load(edits[root / "bom.yaml"])["sources"]
        for key in ("functions", "java", "rust", "sdks"):
            if pins[key]["rev"] != revisions[key] or pins[key]["git"] != URLS[key]:
                raise ValueError(f"Inconsistent BOM source {key}")
        if pins["sdks"]["version"] != version:
            raise ValueError("Inconsistent BOM version")
    elif role == "nanolab":
        patch_pin(".github/workflows/ci.yml", "^  NANOFAAS_PLATFORM_REV: ", SHA, revisions["platform"], "$")
        patch_pin("README.md", "`Nanofaas/nanofaas` at `", SHA, revisions["platform"], "`")
    return {path: data for path, data in edits.items() if path.read_text() != data}


def adopt(paths, version, apply):
    revisions = verify_sources(paths, version)
    target = next(reversed(paths))
    root = paths[target]
    if target == "functions":
        print(f"Run python -m scripts.update_sdk {version} in {root} for {revisions['sdks']}")
        if apply:
            subprocess.run([sys.executable, "-m", "scripts.update_sdk", version], cwd=root, check=True)
        return
    check_catalog_pin(paths["functions"], {"git": URLS["sdks"], "version": version, "rev": revisions["sdks"]})
    for role in ("java", "rust", "platform", "nanolab"):
        edits = stage_updates(role, paths[role], revisions, version)
        if role == target:
            break
        if edits:
            raise ValueError(f"Merge and refresh {role} before updating {target}")
    for path, data in edits.items():
        print("".join(difflib.unified_diff(path.read_text().splitlines(True), data.splitlines(True),
                                           fromfile=str(path), tofile=str(path))), end="")
    if apply:
        for path, data in edits.items():
            path.write_text(data)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("version")
    for role in NAMES:
        parser.add_argument(role, type=Path, nargs=None if role in ("sdks", "functions") else "?")
    parser.add_argument("--apply", action="store_true", help="write changes to the last checkout only")
    args = parser.parse_args()
    try:
        adopt({role: path.resolve() for role in NAMES if (path := getattr(args, role))}, args.version, args.apply)
    except (ValueError, KeyError, OSError, subprocess.SubprocessError, yaml.YAMLError) as exc:
        parser.error(str(exc))
