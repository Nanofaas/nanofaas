import hashlib
import json
import subprocess
import sys
from pathlib import Path

import pytest

from test_helm_rust import (
    BINARY, MANIFEST, ROOT, artifact_fixture, deployment_inputs, module_source,
    render_deployment, write_manifest,
)

sys.path.insert(0, str(ROOT / "scripts"))
from helm_values import distribution_values


SCRIPT = ROOT / "scripts/helm_values.py"
MODULES = ["async-queue", "k8s-deployment-provider"]
IMAGE_ID = "sha256:" + "b" * 64
REVISION = "a" * 40


def distribution(tmp_path, sdk="java", mode="jvm", modules=MODULES):
    component = {
        "kind": "control-plane", "name": "control-plane", "sdk": sdk, "mode": mode,
        "artifact": "control-plane/", "source": {"revision": REVISION, "dirty": False},
        "image": {"reference": "registry:5000/nf/cp:v1", "status": "built", "id": IMAGE_ID},
    }
    sources = [module_source(name, origin or "official")
               for name, _, origin in (identity.partition("@") for identity in modules)]
    report = {"schemaVersion": 2, "tag": "v1", "modules": modules.copy(), "components": [component]}
    if sdk == "java":
        report.update(requestedModules=modules.copy(), effectiveModules=modules.copy(), moduleSources=sources)
    else:
        artifact = tmp_path / "control-plane"
        artifact.mkdir()
        report["modules"] = [s["id"] for s in sources]
        for source in sources:
            if source["origin"] != "official":
                source["revision"] = "e" * 64
        manifest = artifact_fixture(artifact, modules, sources)
        manifest.update(profile="release", target="x86_64-unknown-linux-gnu", lockfileSha256="f" * 64)
        write_manifest(artifact, manifest)
        component["rust"] = {key: manifest[key] for key in (
            "sourceCommit", "binarySha256", "profile", "target", "lockfileSha256")}
        component["rust"]["manifest"] = f"control-plane/{MANIFEST}"
        component["files"] = [
            {"path": f"control-plane/{name}", "sha256": hashlib.sha256((artifact / name).read_bytes()).hexdigest()}
            for name in (MANIFEST, BINARY)
        ]
    return report


def write_report(tmp_path, report):
    path = tmp_path / "distribution.json"
    path.write_text(json.dumps(report), encoding="utf-8")
    return path


@pytest.mark.parametrize("sdk,mode", [("java", "jvm"), ("java", "native"), ("rust", "rust")])
def test_distribution_values(tmp_path, sdk, mode):
    report = distribution(tmp_path, sdk, mode)
    report["components"].append({"kind": "cli", "name": "nanofaas-cli", "image": None})
    path = write_report(tmp_path, report)
    cp = distribution_values(path, None)["controlPlane"]
    assert cp == {"runtime": sdk, "image": {"repository": "registry:5000/nf/cp", "tag": "v1"}, "modules": MODULES}
    output = subprocess.check_output([sys.executable, SCRIPT, path], text=True)
    deployment = render_deployment(tmp_path, json.loads(output)["controlPlane"])
    assert deployment["spec"]["template"]["spec"]["containers"][0]["image"] == "registry:5000/nf/cp:v1"
    args, env = deployment_inputs(deployment)
    assert ("--listen" in args) == (sdk == "rust")
    assert ("JAVA_TOOL_OPTIONS" in env) == (sdk == "java")


@pytest.mark.parametrize("mutate", [
    lambda r, cp, image: r.update(schemaVersion=1),
    lambda r, cp, image: r.update(components=[]),
    lambda r, cp, image: r["components"].append(cp),
    lambda r, cp, image: cp.update(name="another"),
    lambda r, cp, image: cp.update(mode="rust"),
    lambda r, cp, image: cp.update(image=None),
    lambda r, cp, image: image.update(reference="registry:5000/nf/cp"),
    lambda r, cp, image: image.update(reference="registry:5000/nf/cp@" + IMAGE_ID),
    lambda r, cp, image: image.update(reference="registry:5000/nf/cp:other"),
    lambda r, cp, image: image.update(reference="https://registry/nf/cp:v1"),
    lambda r, cp, image: image.update(id=None, platforms=["linux/amd64", "linux/arm64"]),
    lambda r, cp, image: image.update(id="invalid"),
    lambda r, cp, image: image.update(status="published"),
    lambda r, cp, image: image.update(status="published-unverified", digest=IMAGE_ID),
    lambda r, cp, image: image.update(status="failed"),
    lambda r, cp, image: image.update(status="unknown"),
    lambda r, cp, image: r.update(modules=MODULES * 2),
    lambda r, cp, image: r.update(requestedModules=[]),
    lambda r, cp, image: r.update(effectiveModules=[]),
    lambda r, cp, image: r.update(moduleSources=[]),
])
def test_reject_ambiguous_distribution(tmp_path, mutate):
    report = distribution(tmp_path)
    cp = report["components"][0]
    mutate(report, cp, cp["image"])
    path = write_report(tmp_path, report)
    with pytest.raises(ValueError):
        distribution_values(path, None)
    result = subprocess.run([sys.executable, SCRIPT, path], capture_output=True, text=True)
    assert result.returncode != 0 and not result.stdout and "Traceback" not in result.stderr


def test_published_numeric_tag(tmp_path):
    report = distribution(tmp_path, modules=[])
    report["tag"] = "001"
    report["components"][0]["image"].update(
        reference="registry:5000/nf/cp:001", status="published", digest="sha256:" + "c" * 64)
    cp = distribution_values(write_report(tmp_path, report), None)["controlPlane"]
    assert cp["image"]["tag"] == "001"
    assert cp["modules"] == []


@pytest.mark.parametrize("sdk,mode", [("java", "jvm"), ("rust", "rust")])
def test_identity_evidence(tmp_path, sdk, mode):
    external = ["async-queue@vendor", "async-queue@fork"]
    selected = ["async-queue", *external]
    report = distribution(tmp_path, sdk, mode, selected)
    path = write_report(tmp_path, report)
    capabilities = tmp_path / "capabilities.json"
    for data in ({}, {external[0]: {}}, {**dict.fromkeys(external, {}), "async-queue": {}}):
        capabilities.write_text(json.dumps(data))
        with pytest.raises(ValueError, match="module-capabilities"):
            distribution_values(path, capabilities)
    capabilities.write_text(json.dumps(dict.fromkeys(external, {})))
    cp = distribution_values(path, capabilities)["controlPlane"]
    assert cp["modules"] == selected
    assert cp["moduleCapabilities"] == dict.fromkeys(external, {})
    if sdk == "java":
        del report["moduleSources"]
    else:
        report["modules"].pop()
    with pytest.raises(ValueError):
        distribution_values(write_report(tmp_path, report), capabilities)


@pytest.mark.parametrize("change", [
    "artifact", "manifest", "revision", "sourceCommit", "binarySha256", "profile",
    "modules", "files", "file-path", "manifest-hash", "binary-hash", "manifest-data", "binary-data",
    "manifest-link", "binary-link", "directory-link", "report-link",
])
def test_reject_changed_rust_evidence(tmp_path, change):
    report = distribution(tmp_path, "rust", "rust")
    cp = report["components"][0]
    artifact = tmp_path / "control-plane"
    manifest, binary = artifact / MANIFEST, artifact / BINARY
    if change == "artifact":
        cp["artifact"] = "other/"
    elif change == "manifest":
        cp["rust"]["manifest"] = f"control-plane/../control-plane/{MANIFEST}"
    elif change == "revision":
        cp["source"]["revision"] = "d" * 40
    elif change in ("sourceCommit", "binarySha256", "profile"):
        cp["rust"][change] = "bad"
    elif change == "modules":
        report["modules"] = ["sync-queue"]
    elif change == "files":
        cp["files"].pop()
    elif change == "file-path":
        cp["files"][0]["path"] = "../artifact-manifest.json"
    elif change in ("manifest-hash", "binary-hash"):
        cp["files"][int(change == "binary-hash")]["sha256"] = "d" * 64
    elif change in ("manifest-data", "binary-data"):
        with (manifest if change == "manifest-data" else binary).open("ab") as file:
            file.write(b" ")
    path = write_report(tmp_path, report)
    if change.endswith("-link"):
        target = {"manifest-link": manifest, "binary-link": binary, "directory-link": artifact, "report-link": path}[change]
        target.symlink_to(target.rename(tmp_path / "other"))
    with pytest.raises(ValueError):
        distribution_values(path, None)


def test_java_official_modules_without_optional_evidence(tmp_path):
    report = distribution(tmp_path)
    for key in ("requestedModules", "effectiveModules", "moduleSources"):
        del report[key]
    assert distribution_values(write_report(tmp_path, report), None)["controlPlane"]["modules"] == MODULES


@pytest.mark.parametrize("sdk,mode", [("java", "jvm"), ("rust", "rust")])
def test_external_only_does_not_grant_official_capabilities(tmp_path, sdk, mode):
    identity = "async-queue@vendor"
    report = distribution(tmp_path, sdk, mode, [identity])
    path = write_report(tmp_path, report)
    capabilities = tmp_path / "capabilities.json"
    capabilities.write_text('{"async-queue@vendor": {}, "async-queue@vendor": {}}')
    with pytest.raises(ValueError, match="duplicate JSON key"):
        distribution_values(path, capabilities)
    capabilities.write_text(json.dumps({identity: {}}))
    cp = distribution_values(path, capabilities)["controlPlane"]
    assert cp["modules"] == [identity]
    _, env = deployment_inputs(render_deployment(tmp_path, cp))
    assert "NANOFAAS_SCHEDULER_STRATEGY" not in env


def test_generate_from_verified_report(tmp_path):
    path = write_report(tmp_path, distribution(tmp_path))
    output = tmp_path / "values.json"
    digest = hashlib.sha256(path.read_bytes()).hexdigest()
    cmd = [sys.executable, SCRIPT, path, "--report-sha256", digest, "--output", output]
    assert subprocess.check_output(cmd) == b""
    assert json.loads(output.read_text()) == distribution_values(path, None)
    output.unlink()
    path.write_bytes(path.read_bytes() + b" ")
    failed = subprocess.run(cmd, capture_output=True)
    assert failed.returncode and not output.exists()
    assert b"does not match" in failed.stderr


def test_output_refuses_to_replace_unowned_file(tmp_path):
    path = write_report(tmp_path, distribution(tmp_path))
    original = path.read_bytes()
    result = subprocess.run([sys.executable, SCRIPT, path, "--output", path], capture_output=True)
    assert result.returncode and path.read_bytes() == original


@pytest.mark.parametrize("key,value", [
    ("profile", "debug"), ("target", " "), ("lockfileSha256", None), ("lockfileSha256", "XYZ"),
])
def test_bad_rust_build_metadata_even_when_report_matches_manifest(tmp_path, key, value):
    report = distribution(tmp_path, "rust", "rust")
    component = report["components"][0]
    path = tmp_path / "control-plane" / MANIFEST
    manifest = json.loads(path.read_bytes())
    for record in (manifest, component["rust"]):
        if value is None:
            del record[key]
        else:
            record[key] = value
    write_manifest(path.parent, manifest)
    component["files"][0]["sha256"] = hashlib.sha256(path.read_bytes()).hexdigest()
    with pytest.raises(ValueError, match="Rust build metadata"):
        distribution_values(write_report(tmp_path, report), None)
