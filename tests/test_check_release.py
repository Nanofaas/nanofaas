"""Offline checks for the local Docker release verifier."""
from hashlib import sha256
import json
from pathlib import Path
import sys

import pytest
import yaml

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "scripts"))
import check_release


@pytest.fixture
def build(tmp_path):
    recipe = {"name": "release-native", "schemaVersion": 3,
              "controlPlane": {"modules": ["sync-queue"], "container": {"image": "control-plane"},
                               "build": {"mode": "native", "variant": "native-o3-g1", "builder": "container",
                                         "native": {"gc": "G1", "optimization": "3"}}}}
    profile = tmp_path / "recipes/release/native.yaml"
    profile.parent.mkdir(parents=True)
    profile.write_text(yaml.safe_dump(recipe))
    pin = {"rev": "b" * 40, "git": "https://example.org/java", "version": "1"}
    (tmp_path / "bom.yaml").write_text(yaml.safe_dump({"sources": {"java": pin}}))
    image = {"reference": "local/control-plane:v1", "id": "sha256:" + "c" * 64, "status": "built"}
    output = tmp_path / "build/recipes-by-architecture/amd64/release-native"
    path = output / "control-plane/application"
    path.parent.mkdir(parents=True)
    path.write_bytes(b"binary")
    component = {
        "kind": "control-plane", "sdk": "java", "name": "control-plane", "mode": "native",
        "source": {"revision": pin["rev"], "origin": pin["git"], "version": "1", "dirty": False},
        "native": {"gc": "G1", "optimization": "3", "builder": "container", "distribution": "oracle"},
        "variant": "native-o3-g1", "optimization": "3",
        "artifact": "control-plane/", "image": image,
        "files": [{"path": "control-plane/application", "sha256": sha256(b"binary").hexdigest()}],
    }
    report = {
        "schemaVersion": 2, "tag": "v1", "registry": "local", "architecture": "amd64",
        "source": {"revision": "a" * 40, "dirty": False}, "modules": ["sync-queue"],
        "recipe": {"sha256": sha256(profile.read_bytes()).hexdigest(),
                   "name": "release-native", "schemaVersion": 3}, "components": [component],
    }
    actual = {"Id": image["id"], "Architecture": "amd64", "Os": "linux"}

    def verify():
        (output / "distribution.json").write_text(json.dumps(report))
        return check_release.verify_release(tmp_path, "a" * 40, "amd64", "native", "local", "v1",
                                            lambda ref: actual)

    return verify, report, component, actual


def test_local_release(build):
    verify, *_ = build
    assert verify() == {"local/control-plane:v1"}


def test_migration_sample_has_separate_recipe_and_output(build, tmp_path):
    _, report, _, actual = build
    profile = tmp_path / "tests/fixtures/migration-sample.yaml"
    profile.parent.mkdir(parents=True)
    source = tmp_path / "recipes/release/native.yaml"
    profile.write_text(source.read_text().replace("release-native", "migration-sample"))
    output = tmp_path / "build/recipes-by-architecture/amd64"
    (output / "release-native").rename(output / "migration-sample")
    report["recipe"].update(name="migration-sample", sha256=sha256(profile.read_bytes()).hexdigest())
    (output / "migration-sample/distribution.json").write_text(json.dumps(report))
    args = (tmp_path, "a" * 40, "amd64")
    assert check_release.verify_release(*args, "migration-sample", "local", "v1",
                                        lambda ref: actual) == {"local/control-plane:v1"}
    # Even a sample report copied to the official directory cannot qualify default.
    (output / "migration-sample").rename(output / "release-default")
    source.rename(source.with_name("default.yaml"))
    with pytest.raises(ValueError, match="identity"):
        check_release.verify_release(*args, "default", "local", "v1", lambda ref: actual)


def test_rejects_unreported_staged_library(build, tmp_path):
    verify, *_ = build
    directory = tmp_path / "build/recipes-by-architecture/amd64/release-native/control-plane"
    (directory / "libjava.so").write_bytes(b"unverified")
    with pytest.raises(ValueError, match="inventory"):
        verify()


def test_rejects_symlink_to_matching_bytes(build, tmp_path):
    verify, *_ = build
    path = tmp_path / "build/recipes-by-architecture/amd64/release-native/control-plane/application"
    original = path.rename(tmp_path / "outside")
    path.symlink_to(original)
    with pytest.raises(ValueError, match="staged file"):
        verify()


@pytest.mark.parametrize("change", [
    lambda r, c, i: r.update(architecture="arm64"),
    lambda r, c, i: r["source"].update(revision="d" * 40),
    lambda r, c, i: r["recipe"].update(sha256="e" * 64),
    lambda r, c, i: r["components"].append(c),
    lambda r, c, i: c.update(variant="wrong"),
    lambda r, c, i: c.update(optimization="2"),
    lambda r, c, i: c.update(sdk="java-lite"),
    lambda r, c, i: c["source"].update(dirty=True),
    lambda r, c, i: c["native"].update(builder="host"),
    lambda r, c, i: c["files"][0].update(path="../application"),
    lambda r, c, i: c["files"][0].update(sha256="f" * 64),
    lambda r, c, i: c.update(files=[]),
    lambda r, c, i: c["image"].update(reference="local/other:v1"),
    lambda r, c, i: i.update(Id="sha256:" + "d" * 64),
    lambda r, c, i: i.update(Architecture="arm64"),
])
def test_rejects_mismatched_release(build, change):
    verify, report, component, actual = build
    change(report, component, actual)
    with pytest.raises(ValueError):
        verify()


def test_rust_release_checks_the_pinned_binary(build, tmp_path):
    _, report, row, actual = build
    recipe = {"name": "release-rust", "schemaVersion": 3,
              "controlPlane": {"modules": report["modules"], "container": {"image": "control-plane"},
                               "build": {"mode": "rust", "profile": "release"}}}
    raw = yaml.safe_dump(recipe).encode()
    (tmp_path / "recipes/release/rust.yaml").write_bytes(raw)
    report["recipe"].update(name=recipe["name"], sha256=sha256(raw).hexdigest())
    bom = tmp_path / "bom.yaml"
    bom.write_text(bom.read_text().replace("java", "rust"))
    row["source"]["origin"] = row["source"]["origin"].replace("java", "rust")
    row.update(sdk="rust", mode="rust", rust={"profile": "release",
               "target": "x86_64-unknown-linux-gnu", "sourceCommit": row["source"]["revision"],
               "binarySha256": row["files"][0]["sha256"]})
    for key in ("native", "optimization", "variant"):
        del row[key]
    parent = tmp_path / "build/recipes-by-architecture/amd64"
    output = parent / "release-rust"
    (parent / "release-native").rename(output)
    row["files"][0]["path"] = "control-plane/nanofaas-control-plane"
    (output / "control-plane/application").rename(output / row["files"][0]["path"])

    def verify():
        (output / "distribution.json").write_text(json.dumps(report))
        return check_release.verify_release(tmp_path, "a" * 40, "amd64", "rust", "local", "v1",
                                            lambda ref: actual)

    assert verify() == {"local/control-plane:v1"}
    row["rust"]["binarySha256"] = "f" * 64
    with pytest.raises(ValueError, match="Rust build"):
        verify()
