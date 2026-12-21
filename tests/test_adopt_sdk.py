"""Offline Git fixtures for staged SDK adoption."""
import json
from pathlib import Path
import subprocess
import sys

import pytest
import yaml

SCRIPT = Path(__file__).resolve().parents[1] / "scripts/adopt_sdk.py"
OLD = "0" * 40


def git(root, *args):
    return subprocess.check_output(["git", "-C", root, *args], text=True).strip()


def save(root):
    git(root, "add", ".")
    git(root, "-c", "user.name=Test", "-c", "user.email=test@example.org",
        "commit", "-qm", "snapshot")
    return git(root, "rev-parse", "HEAD")


@pytest.fixture
def chain(tmp_path, monkeypatch):
    monkeypatch.setenv("GIT_CONFIG_COUNT", "1")
    monkeypatch.setenv("GIT_CONFIG_KEY_0", f"url.file://{tmp_path}/.insteadOf")
    monkeypatch.setenv("GIT_CONFIG_VALUE_0", "https://github.com/Nanofaas/")
    monkeypatch.setenv("GIT_ALLOW_PROTOCOL", "file")

    def repo(name, files):
        root = tmp_path / name
        root.mkdir()
        git(root, "init", "-q", "-b", "main")
        git(root, "remote", "add", "origin", f"https://github.com/Nanofaas/{name}")
        for path, content in files.items():
            dest = root / path
            dest.parent.mkdir(parents=True, exist_ok=True)
            dest.write_text(content)
        save(root)
        return root

    sdk = repo("nanofaas-sdks", {"catalog.yaml": "version: 1.2.3\n"})
    for tag in ("v1.2.3", "sdks/go/v1.2.3"):
        git(sdk, "tag", tag)

    functions = repo("nanofaas-functions", {
        "scripts/__init__.py": "",
        "scripts/update_sdk.py": "import sys\nprint('updater', sys.argv[1])\n",
    })
    java = repo("nanofaas-control-plane-java", {
        "gradle.properties": f"nanofaasSdkVersion=1.2.2\nnanofaasSdkCommit={OLD}\n",
        ".github/workflows/gitops.yml":
            f"repository: Nanofaas/nanofaas-functions\nref: '{OLD}'\n",
        "docs/one-shot.md": f'git -C "$catalog" checkout --detach {OLD}\n',
    })
    rust = repo("nanofaas-control-plane-rust", {
        ".github/workflows/ci.yml":
            f"repository: Nanofaas/nanofaas-functions\nref: '{OLD}'\n",
    })
    platform = repo("nanofaas", {"bom.yaml": f"""sources:
  sdks:
    git: https://github.com/Nanofaas/nanofaas-sdks
    rev: '{OLD}'
    version: 1.2.2
  java:
    git: https://github.com/Nanofaas/nanofaas-control-plane-java
    rev: '{OLD}'
  functions:
    git: https://github.com/Nanofaas/nanofaas-functions
    rev: '{OLD}'
  rust:
    git: https://github.com/Nanofaas/nanofaas-control-plane-rust
    rev: '{OLD}'
"""})
    lab = repo("nanolab", {
        "README.md": f"Use `Nanofaas/nanofaas` at `{OLD}`.\n",
        ".github/workflows/ci.yml": f"  NANOFAAS_PLATFORM_REV: {OLD}\n",
    })
    return sdk, functions, java, rust, platform, lab


def invoke(*repos, apply=False, error=None):
    cmd = [sys.executable, SCRIPT, "1.2.3", *repos]
    if apply:
        cmd.append("--apply")
    result = subprocess.run(cmd, text=True, capture_output=True)
    if error:
        assert result.returncode != 0 and error in result.stderr, result.stderr
    else:
        assert result.returncode == 0, result.stderr
    return result.stdout


def pin_catalog(sdk, functions):
    sha = git(sdk, "rev-parse", "HEAD")
    git(functions, "update-index", "--add", "--cacheinfo", f"160000,{sha},.nanofaas/sdk")
    (functions / ".nanofaas/sdk").mkdir(parents=True)
    path = functions / "functions/words/go/deploy.yaml"
    path.parent.mkdir(parents=True)
    path.write_text(json.dumps({"sdkSource": {
        "git": "https://github.com/Nanofaas/nanofaas-sdks", "rev": sha, "version": "1.2.3"}}))
    return save(functions)


def test_rollout(chain):
    sdk, functions, java, rust, platform, lab = chain
    assert "updater" not in invoke(sdk, functions)
    assert "updater 1.2.3" in invoke(sdk, functions, apply=True)
    fn = pin_catalog(sdk, functions)
    assert fn in invoke(sdk, functions, java)
    assert not git(java, "status", "--porcelain")
    invoke(sdk, functions, java, apply=True)
    assert fn in (java / "docs/one-shot.md").read_text()
    server = save(java)
    invoke(*chain[:5], apply=True, error="rust")
    assert not git(platform, "status", "--porcelain")
    assert fn in invoke(*chain[:4])
    assert not git(rust, "status", "--porcelain")
    invoke(*chain[:4], apply=True)
    assert fn in (rust / ".github/workflows/ci.yml").read_text()
    rust_rev = save(rust)
    invoke(*chain[:5], apply=True)
    pins = yaml.safe_load((platform / "bom.yaml").read_text())["sources"]
    assert pins["sdks"]["rev"] == git(sdk, "rev-parse", "HEAD")
    assert pins["sdks"]["version"] == "1.2.3"
    assert pins["functions"]["rev"] == fn and pins["java"]["rev"] == server
    assert pins["rust"]["rev"] == rust_rev
    platform_rev = save(platform)
    invoke(*chain, apply=True)
    assert platform_rev in (lab / "README.md").read_text()
    assert platform_rev in (lab / ".github/workflows/ci.yml").read_text()


def test_refuse_unverified_inputs(chain):
    sdk, functions, java, rust, platform, lab = chain
    invoke(sdk, functions, java, apply=True, error="gitlink")
    pin_catalog(sdk, functions)
    invoke(*chain, apply=True, error="java")
    assert not git(lab, "status", "--porcelain")
    (java / "local").write_text("mine")
    invoke(sdk, functions, java, apply=True, error="clean")
    git(sdk, "tag", "-d", "sdks/go/v1.2.3")
    invoke(sdk, functions, apply=True, error="tag")


def test_reject_drift_before_writing(chain):
    sdk, functions, java, *_ = chain
    pin_catalog(sdk, functions)
    (java / "docs/one-shot.md").write_text("missing pin")
    save(java)
    invoke(sdk, functions, java, apply=True, error="one-shot.md")
    assert not git(java, "status", "--porcelain")


def test_reject_split_tags_and_unmerged_checkout(chain):
    sdk, functions, *_ = chain
    (sdk / "extra").write_text("different")
    save(sdk)
    git(sdk, "tag", "v1.2.3", "-f")
    invoke(sdk, functions, apply=True, error="tag")
    git(sdk, "tag", "sdks/go/v1.2.3", "-f")
    git(functions, "switch", "-qc", "candidate")
    (functions / "extra").write_text("not merged")
    save(functions)
    invoke(sdk, functions, apply=True, error="clean checkout")


def test_reject_manifest_mismatch(chain):
    sdk, functions, java, *_ = chain
    pin_catalog(sdk, functions)
    path = functions / "functions/words/go/deploy.yaml"
    path.write_text(path.read_text().replace("1.2.3", "1.2.2"))
    save(functions)
    invoke(sdk, functions, java, apply=True, error="deploy.yaml")
    assert not git(java, "status", "--porcelain")


def test_reject_linked_target(chain):
    sdk, functions, java, *_ = chain
    pin_catalog(sdk, functions)
    path = java / "docs/one-shot.md"
    outside = java.parent / "outside"
    path.rename(outside)
    path.symlink_to(outside)
    save(java)
    invoke(sdk, functions, java, apply=True, error="linked file")
    assert OLD in outside.read_text()
    assert not git(java, "status", "--porcelain")
