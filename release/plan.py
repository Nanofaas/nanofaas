"""Translate qualified localhost references into immutable GHCR destinations."""

import json
import re
from hashlib import sha256

import yaml
from scripts.check_release_matrix import ARCHES, REGISTRY, verified_reports

from .versions import CHART, version_number

REPOSITORY = "Nanofaas/nanofaas"
DESTINATION = "ghcr.io/miciav/nanofaas"


def digest(data):
    return "sha256:" + sha256(data).hexdigest()


def validate_version(root, tag):
    bom = yaml.safe_load((root / "bom.yaml").read_bytes())
    version = bom["version"]
    version_number(version)
    chart = yaml.safe_load((root / CHART / "Chart.yaml").read_bytes())
    if tag != f"v{version}" or {
        version,
        bom["sources"]["java"]["version"],
        chart["version"],
        chart["appVersion"],
    } != {version}:
        raise ValueError("Tag, platform, Java and chart versions must agree")
    return bom


def check_qualification(data, expected):
    if any(data.get(k) != v for k, v in expected.items()):
        raise ValueError("Qualification does not match the worker report")
    qr = data["qualification"]
    images = expected["images"]

    def image(name):
        return images[f"{REGISTRY}/{name}:{expected['tag']}"]

    sdk = "rust" if expected["profile"] == "release-rust" else "java"
    if (
        qr.get("smoke") != "passed"
        or qr.get("architecture") != expected["architecture"]
        or qr.get("controlPlaneId") != image("control-plane")
        or qr.get("functionId") != image(f"{sdk}-qr-code")
        or not all(re.fullmatch("[a-f0-9]{64}", qr.get(k, "")) for k in ("pngSha256", "payloadSha256"))
    ):
        raise ValueError("Invalid QR smoke result")
    return qr


def plan(root, reports, revision, tag, qualifications=()):
    if not re.fullmatch("[a-f0-9]{40}", revision):
        raise ValueError("Expected the full platform commit")
    bom = validate_version(root, tag)
    predicate = {
        "schemaVersion": 2,
        "repository": REPOSITORY,
        "version": tag,
        "sourceCommit": revision,
        "sourceTag": tag,
        "sources": bom["sources"],
        "bomDigest": digest((root / "bom.yaml").read_bytes()),
        "pluginVersion": bom["pluginVersion"],
        "reports": {},
        "qr": {},
    }
    singles, indexes, aliases, evidence = {}, {}, {}, {}
    for arch, flavor, raw, report, _ in verified_reports(root, reports, revision):
        worker = f"release-{arch}-{flavor}"
        predicate["reports"][worker] = digest(raw)
        ids = {}
        for row in report["components"]:
            image = row["image"]
            if image is None:
                continue
            if image["status"] != "built" or not re.fullmatch("sha256:[a-f0-9]{64}", image["id"]):
                raise ValueError(f"Unverified image in {worker}")
            ids[image["reference"]] = image["id"]
            # The Rust control plane profile is qualified independently of the public inventory.
            if flavor == "rust":
                continue
            name = image["reference"].removeprefix(REGISTRY + "/").split(":")[0]
            if not re.fullmatch("[a-z0-9]+(?:[._-][a-z0-9]+)*", name):
                raise ValueError(f"Invalid image name {name}")
            base = f"{DESTINATION}/{name}:{tag}"
            suffix = "" if flavor == "default" else f"-{flavor}"
            ref, index = f"{base}-{arch}{suffix}", base + suffix
            singles[ref] = {"id": image["id"], "arch": arch}
            indexes.setdefault(index, {})[arch] = ref
            if flavor == "native":
                aliases[base] = index
        evidence[arch, report["recipe"]["name"]] = {
            "architecture": arch,
            "profile": report["recipe"]["name"],
            "platformCommit": revision,
            "tag": report["tag"],
            "registry": REGISTRY,
            "images": ids,
            "distributionSha256": digest(raw),
            "bomSha256": predicate["bomDigest"],
            "recipeSha256": "sha256:" + report["recipe"]["sha256"],
        }
    if any(set(members) != set(ARCHES) for members in indexes.values()) or len(
        set(singles) | set(indexes) | set(aliases)
    ) != len(singles) + len(indexes) + len(aliases):
        raise ValueError("Incomplete or overlapping publication targets")
    for path in qualifications:
        data = json.loads(path.read_bytes())
        key = data["architecture"], data["profile"]
        label = f"{key[0]}-{key[1].removeprefix('release-')}"
        if key not in evidence or label in predicate["qr"]:
            raise ValueError("Unexpected or duplicate qualification")
        predicate["qr"][label] = check_qualification(data, evidence[key])
    return {"images": singles, "indexes": indexes, "aliases": aliases, "predicate": predicate}
