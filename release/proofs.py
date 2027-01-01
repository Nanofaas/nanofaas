"""Sign each distinct repository digest and collect verified publication evidence."""

import base64
import json
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

from .plan import digest
from .registry import command, inspect, pinned

PUBLIC_KEY = Path(__file__).with_name("cosign.pub")


def save(path, data):
    path.write_text(json.dumps(data, sort_keys=True, indent=2) + "\n")


def check_key(key):
    if command("cosign", "public-key", "--key", key).strip() != PUBLIC_KEY.read_bytes().strip():
        raise ValueError("The signing key does not match release/cosign.pub")


def check_attestation(raw, subject, predicate):
    repo, value = subject.split("@sha256:")
    expected = [{"name": repo, "digest": {"sha256": value}}]
    for line in raw.splitlines():
        statement = json.loads(base64.b64decode(json.loads(line)["payload"], validate=True))
        if (
            statement["subject"] == expected
            and statement["predicateType"] == "https://cosign.sigstore.dev/attestation/v1"
            and json.loads(statement["predicate"]["Data"]) == predicate
        ):
            return
    raise ValueError(f"No matching signed predicate for {subject}")


def check_sbom(raw, subject):
    repo, value = subject.split("@")
    data = json.loads(raw)
    if not data["spdxVersion"].startswith("SPDX-") or not any(
        p["name"] == repo and p.get("versionInfo") == value for p in data["packages"]
    ):
        raise ValueError(f"Wrong SBOM subject for {subject}")


def prove(subject, arch, directory, key, predicate):
    repo, value = subject.split("@sha256:")
    folder = directory / "proofs" / repo.split("/")[-1] / value
    folder.mkdir(parents=True)
    tag = f"{repo}:sha256-{value}"
    if inspect(tag + ".sig") is None:
        command("cosign", "sign", "--yes", "--key", key, subject)
    signature = command("cosign", "verify", "--key", PUBLIC_KEY, subject)
    if not any(
        s["critical"]["image"]["docker-manifest-digest"] == "sha256:" + value for s in json.loads(signature)
    ):
        raise ValueError(f"Wrong signature for {subject}")
    (folder / "signature.json").write_bytes(signature)

    path = directory / "predicate.json"
    if inspect(tag + ".att") is None:
        command("cosign", "attest", "--yes", "--key", key, "--type", "custom", "--predicate", path, subject)
    raw = command("cosign", "verify-attestation", "--key", PUBLIC_KEY, "--type", "custom", subject)
    check_attestation(raw, subject, predicate)
    (folder / "attestation.jsonl").write_bytes(raw)

    sbom = folder / "image.spdx.json"
    if inspect(tag + ".sbom") is None:
        command(
            "syft", "scan", "registry:" + subject, "--platform", "linux/" + arch, "-o", f"spdx-json={sbom}"
        )
        check_sbom(sbom.read_bytes(), subject)
        command("cosign", "attach", "sbom", "--sbom", sbom, "--type", "spdx", subject)
    raw = command("cosign", "download", "sbom", subject)
    check_sbom(raw, subject)
    if sbom.exists() and json.loads(raw) != json.loads(sbom.read_bytes()):
        raise ValueError(f"SBOM upload mismatch for {subject}")
    sbom.write_bytes(raw)
    save(
        folder / "verified.json",
        {"subject": subject, "predicate": digest(path.read_bytes()), "sbom": digest(raw)},
    )
    return subject, digest(raw)


def sign(targets, digests, directory, key):
    predicate = dict(targets["predicate"], imageDigests=digests)
    save(directory / "predicate.json", predicate)
    subjects = {
        pinned(ref, value): targets["images"].get(ref, {}).get("arch", "amd64")
        for ref, value in digests.items()
    }

    def verify(subject):
        return prove(subject, subjects[subject], directory, key, predicate)

    with ThreadPoolExecutor(max_workers=4) as pool:
        save(directory / "signed.json", dict(pool.map(verify, subjects)))
