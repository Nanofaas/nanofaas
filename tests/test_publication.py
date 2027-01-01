"""Exercise publication without GitHub, a Docker daemon or signing credentials."""

import base64
import io
import json
import shutil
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
from release.plan import DESTINATION, REPOSITORY, digest, export_refs, plan
from release.versions import CHART, IMAGE_VERSIONS

TAG = "v" + yaml.safe_load((ROOT / "bom.yaml").read_bytes())["version"]
REV = "a" * 40


def release_inputs(tmp_path, updated):
    """Test full and partial publication even when the checkout itself is selective."""
    root = tmp_path / "inputs"
    shutil.copytree(ROOT / "recipes/release", root / "recipes/release")
    shutil.copytree(ROOT / CHART, root / CHART)
    previous = "0.24.0"
    versions = {role: TAG[1:] if role in updated else previous for role in ("java", "functions", "watchdog")}
    (root / "release").mkdir()
    (root / IMAGE_VERSIONS).write_text(yaml.safe_dump(versions))
    bom = yaml.safe_load((ROOT / "bom.yaml").read_bytes())
    bom["sources"]["java"]["version"] = versions["java"]
    (root / "bom.yaml").write_text(yaml.safe_dump(bom))
    chart = root / CHART / "Chart.yaml"
    chart.write_text(yaml.safe_dump(dict(version=TAG[1:], appVersion=versions["java"])))
    values = root / CHART / "values.yaml"
    values.write_text(yaml.safe_dump({"demos": {"functions": []}}))
    return root


def test_plan_has_only_the_approved_inventory(reports):
    root = release_inputs(reports, {"java", "functions", "watchdog"})
    targets = plan(root, reports, REV, TAG)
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


@pytest.mark.parametrize(
    ("updated", "count", "workers"),
    [({"java"}, 7, 4), ({"functions"}, 164, 6), ({"watchdog"}, 3, 2), (set(), 0, 0)],
)
def test_selective_promotion_only_loads_pushes_and_signs_changed_images(
    reports, monkeypatch, updated, count, workers
):
    targets = plan(release_inputs(reports, updated), reports, REV, TAG)
    refs = set(targets["images"]) | set(targets["indexes"]) | set(targets["aliases"])
    assert len(refs) == count
    assert len(targets["reused"]) == 174 - count
    assert len(targets["workers"]) == workers
    exported = set()
    for path in reports.glob("release-*/distribution.json"):
        local = export_refs(reports / "inputs", json.loads(path.read_bytes()))
        exported.update(ref.replace("127.0.0.1:5000/nanofaas", DESTINATION) for ref in local)
    assert exported == set(targets["images"])
    assert all(":v0.24.0" in ref for ref in targets["reused"])
    assert all(":" + TAG in ref for ref in refs)
    if "functions" not in updated:
        assert all("/control-plane:" in ref or "/watchdog:" in ref for ref in refs)
    else:
        assert all("/control-plane:" not in ref and "/watchdog:" not in ref for ref in refs)
        assert any("/java-warm-echo:" in ref for ref in refs)

    loaded, pushed, signed, verified = [], [], [], []

    def verify(ref):
        verified.append(ref)
        return digest(b"previous")

    def publish(selected):
        pushed.extend([*selected["images"], *selected["indexes"], *selected["aliases"]])
        return {ref: digest(b"published") for ref in pushed}

    monkeypatch.setattr(cli, "verified_index", verify)
    monkeypatch.setattr(cli, "publish", publish)
    monkeypatch.setattr(cli, "sign", lambda _, digests, *args: signed.extend(digests))
    monkeypatch.setattr(cli, "check_key", lambda *_: None)
    monkeypatch.setattr(cli.shutil, "which", lambda name: name)
    monkeypatch.setattr(
        artifacts, "load_worker", lambda _, rev, arch, flavor, *args: loaded.append(f"{arch}-{flavor}")
    )
    files = {"images-" + worker: {} for worker in targets["workers"]}
    key = reports / "test.key" if count else None
    if key:
        key.touch()
    image = cli.publish_images(reports, targets, files, reports, key)
    assert sorted(loaded) == targets["workers"]
    assert set(pushed) == set(signed) == refs
    assert verified == ([] if "java" in updated else [f"{DESTINATION}/control-plane:v0.24.0"])
    expected = digest(b"published" if "java" in updated else b"previous")
    assert image == f"{DESTINATION}/control-plane@{expected}"


def test_reused_control_plane_requires_signed_multiplatform_index(monkeypatch):
    raw = json.dumps(
        {"manifests": [{"platform": {"os": "linux", "architecture": arch}} for arch in ("amd64", "arm64")]}
    ).encode()
    calls = []

    def command(*args):
        calls.append(args)
        return json.dumps([{"critical": {"image": {"docker-manifest-digest": digest(raw)}}}]).encode()

    monkeypatch.setattr(proofs, "inspect", lambda _: raw)
    monkeypatch.setattr(proofs, "command", command)
    assert proofs.verified_index("repo:v0.25.0") == digest(raw)
    assert calls == [("cosign", "verify", "--key", proofs.PUBLIC_KEY, "repo@" + digest(raw))]
    monkeypatch.setattr(proofs, "inspect", lambda _: None)
    with pytest.raises(ValueError, match="Missing"):
        proofs.verified_index("repo:v0.25.0")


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


def test_reused_digest_gets_current_attestation_once(monkeypatch, tmp_path):
    subject = "repo@sha256:" + "a" * 64
    predicate = {"version": "v0.26.0"}

    def envelope(version):
        statement = {
            "subject": [{"name": "repo", "digest": {"sha256": "a" * 64}}],
            "predicateType": "https://cosign.sigstore.dev/attestation/v1",
            "predicate": {"Data": json.dumps({"version": version})},
        }
        return json.dumps({"payload": base64.b64encode(json.dumps(statement).encode()).decode()})

    calls = []
    data = [envelope("v0.25.0")]

    def command(*args):
        calls.append(args[1])
        if args[1] == "attest":
            data.append(envelope("v0.26.0"))
        return "\n".join(data).encode()

    monkeypatch.setattr(proofs, "command", command)
    monkeypatch.setattr(proofs, "inspect", lambda _: b"existing")
    for _ in range(2):
        proofs.attest(subject, "repo:tag", tmp_path / "key", tmp_path / "predicate.json", predicate)
    assert calls.count("attest") == 1
