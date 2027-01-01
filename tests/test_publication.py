"""Exercise publication without GitHub, a Docker daemon or signing credentials."""

import base64
import io
import json
import sys
import tarfile
from pathlib import Path
from types import SimpleNamespace
from zipfile import ZipFile

import pytest
import yaml

pytest_plugins = ("test_release_matrix",)

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
from release import __main__ as cli
from release import artifacts, proofs, registry
from release.plan import DESTINATION, REPOSITORY, digest, plan

TAG = "v" + yaml.safe_load((ROOT / "bom.yaml").read_bytes())["version"]
REV = "a" * 40


def test_plan_has_only_the_approved_inventory(reports):
    targets = plan(ROOT, reports, REV, TAG)
    assert len(targets["images"]) == 108
    assert len(targets["indexes"]) == 54
    assert len(targets["aliases"]) == 12
    assert len(targets["predicate"]["reports"]) == 8
    control = f"{DESTINATION}/control-plane:{TAG}"
    assert targets["aliases"][control] == control + "-native"
    assert targets["indexes"][control + "-jvm"] == {
        arch: f"{control}-{arch}-jvm" for arch in ("amd64", "arm64")
    }
    assert not any(ref.endswith("-rust") for ref in targets["images"])
    with pytest.raises(ValueError, match="versions"):
        plan(ROOT, reports, REV, TAG + "-latest")


def test_qr_must_match_the_worker(reports):
    raw = (reports / "release-arm64-jvm/distribution.json").read_bytes()
    report = json.loads(raw)
    images = {r["image"]["reference"]: r["image"]["id"] for r in report["components"]}

    def image(name):
        return images[f"{report['registry']}/{name}:{report['tag']}"]

    proof = dict(
        platformCommit=REV,
        profile="release-jvm",
        architecture="arm64",
        registry=report["registry"],
        tag=report["tag"],
        recipeSha256="sha256:" + report["recipe"]["sha256"],
        images=images,
        distributionSha256=digest(raw),
        bomSha256=digest((ROOT / "bom.yaml").read_bytes()),
        qualification=dict(
            architecture="arm64",
            smoke="passed",
            controlPlaneId=image("control-plane"),
            functionId=image("java-qr-code"),
            pngSha256="e" * 64,
            payloadSha256="c" * 64,
        ),
    )
    path = reports / "qualification.json"
    path.write_text(json.dumps(proof))
    assert plan(ROOT, reports, REV, TAG, [path])["predicate"]["qr"] == {"arm64-jvm": proof["qualification"]}
    for change in (
        {"platformCommit": "d" * 40},
        {"qualification": dict(proof["qualification"], smoke="failed")},
        {"qualification": dict(proof["qualification"], functionId=image("control-plane"))},
    ):
        path.write_text(json.dumps({**proof, **change}))
        with pytest.raises(ValueError):
            plan(ROOT, reports, REV, TAG, [path])


def test_registry_resume_and_conflict(monkeypatch):
    base = f"{DESTINATION}/control-plane:{TAG}"
    members = {a: f"{base}-{a}-native" for a in ("amd64", "arm64")}
    targets = {
        "images": {ref: {"arch": arch, "id": digest(arch.encode())} for arch, ref in members.items()},
        "indexes": {base + "-native": members},
        "aliases": {base: base + "-native"},
    }
    registry_data, calls = {}, []

    def command(*args):
        calls.append(args)
        if args[:3] == ("docker", "image", "push"):
            ref = args[-1]
            registry_data[ref] = json.dumps(
                {"config": {"digest": targets["images"][ref]["id"]}, "layers": [{}]}
            ).encode()
        elif "create" in args:
            ref = args[5]
            if ref == base:
                registry_data[ref] = registry_data[base + "-native"]
            else:
                manifest = [
                    {"platform": {"os": "linux", "architecture": arch}, "digest": arg.split("@")[1]}
                    for arch, arg in zip(members, args[6:], strict=True)
                ]
                registry_data[ref] = json.dumps({"manifests": manifest}).encode()

    monkeypatch.setattr(registry, "command", command)
    monkeypatch.setattr(registry, "inspect", registry_data.get)
    digests = registry.publish(targets)
    assert len(digests) == 4 and len(set(digests.values())) == 3
    calls.clear()
    assert registry.publish(targets) == digests
    assert not calls
    del registry_data[members["amd64"]]
    registry_data[members["arm64"]] = b'{"config":{"digest":"other"},"layers":[{}]}'
    with pytest.raises(ValueError, match="Conflicting"):
        registry.publish(targets)
    assert not calls


def test_publication_requires_a_successful_qualification_on_a_trusted_ref():
    repo = {"full_name": REPOSITORY}
    run = dict(
        repository=repo,
        head_repository=repo,
        path=".github/workflows/release-qualification.yml",
        event="push",
        head_branch=TAG,
        head_sha=REV,
        status="completed",
        conclusion="success",
    )
    artifacts.check_run(run, TAG, REV)
    artifacts.check_run(dict(run, event="workflow_dispatch", head_branch="main"), TAG, REV)
    for change in (
        dict(event="pull_request"),
        dict(head_branch="dev"),
        dict(head_sha="b" * 40),
        dict(conclusion="failure"),
        dict(path="other"),
        dict(head_repository={"full_name": "fork"}),
    ):
        with pytest.raises(ValueError):
            artifacts.check_run({**run, **change}, TAG, REV)


@pytest.mark.parametrize("name", ["control-plane/../../outside", "/tmp/file", "other/file"])
def test_worker_cannot_write_outside_its_directory(tmp_path, name):
    path = tmp_path / "files.tar.gz"
    with tarfile.open(path, "w:gz") as archive:
        archive.addfile(tarfile.TarInfo(name), io.BytesIO())
    with pytest.raises(ValueError):
        artifacts.extract_files(path, {"components": [{"files": [{"path": name}]}]}, tmp_path)


def test_dry_run_never_loads_or_publishes(monkeypatch, tmp_path):
    def fetch(work, tag, run, qualifications):
        assert tag == TAG and run == 42
        return {"predicate": {}}, {}

    monkeypatch.setattr(cli, "fetch_plan", fetch)
    monkeypatch.setattr(cli, "load_workers", lambda *_: pytest.fail("unexpected decryption"))
    monkeypatch.setattr(cli, "publish", lambda *_: pytest.fail("unexpected push"))
    args = SimpleNamespace(
        confirm=None, key=None, output=tmp_path / "plan", run=42, tag=TAG, qualification=[]
    )
    cli.promote(args)
    assert (args.output / "plan.json").is_file()
    args.confirm = "wrong"
    with pytest.raises(ValueError, match="confirm"):
        cli.promote(args)

    args.output = tmp_path / "live"
    args.confirm = TAG
    args.plan_sha256 = "0" * 64
    args.key = tmp_path / "test.key"
    args.key.touch()
    monkeypatch.setattr(cli, "check_key", lambda *_: None)
    monkeypatch.setattr(cli.shutil, "which", lambda name: name)
    with pytest.raises(ValueError, match="changed"):
        cli.promote(args)


def test_artifact_digest_is_verified_before_extraction(monkeypatch, tmp_path):
    payload = io.BytesIO()
    with ZipFile(payload, "w") as archive:
        archive.writestr("distribution.json", b"report")
    raw = payload.getvalue()
    monkeypatch.setattr(artifacts.subprocess, "run", lambda args, **kw: kw["stdout"].write(raw))
    artifact = {"name": "worker", "id": 123, "expired": False, "digest": digest(b"tampered")}
    with pytest.raises(ValueError, match="digest mismatch"):
        artifacts.download(artifact, tmp_path, ["distribution.json"])
    assert not list(tmp_path.iterdir())
    artifacts.download(dict(artifact, digest=digest(raw)), tmp_path, ["distribution.json"])
    assert (tmp_path / "distribution.json").read_bytes() == b"report"


def test_evidence_binds_the_signed_predicate_and_spdx_to_the_digest():
    repo, value = DESTINATION + "/control-plane", "a" * 64
    subject = f"{repo}@sha256:{value}"
    data = {
        "subject": [{"name": repo, "digest": {"sha256": value}}],
        "predicateType": "https://cosign.sigstore.dev/attestation/v1",
        "predicate": {"Data": json.dumps({"sourceCommit": REV})},
    }
    envelope = json.dumps({"payload": base64.b64encode(json.dumps(data).encode()).decode()})
    sbom = json.dumps(
        {"spdxVersion": "SPDX-2.3", "packages": [{"name": repo, "versionInfo": "sha256:" + value}]}
    )
    proofs.check_attestation(envelope, subject, {"sourceCommit": REV})
    proofs.check_sbom(sbom, subject)
    with pytest.raises(ValueError):
        proofs.check_attestation(envelope, subject, {"sourceCommit": "wrong"})
    with pytest.raises(ValueError):
        proofs.check_sbom(sbom, subject + "0")


def test_workflow_is_manual_and_secrets_are_isolated():
    workflow = yaml.safe_load((ROOT / ".github/workflows/release-publish.yml").read_text())
    assert set(workflow[True]) == {"workflow_dispatch"}
    assert workflow["permissions"] == {"contents": "read", "actions": "read"}
    dry, live = workflow["jobs"]["plan"], workflow["jobs"]["publish"]
    assert "refs/heads/main" in dry["if"] and "secrets." not in str(dry)
    assert live["environment"] == "release" and live["needs"] == "plan"
    assert "inputs.confirm == inputs.tag" in live["if"]
    assert "--confirm" in str(live) and "nanolab" not in str(live).lower()
