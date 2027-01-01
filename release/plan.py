"""Translate qualified localhost references into immutable GHCR destinations."""

import json
import re
from dataclasses import asdict
from hashlib import sha256

import yaml

from scripts.check_release_matrix import ARCHES, REGISTRY, verified_reports

from .versions import (
    DESTINATION,
    IMAGE_VERSIONS,
    ImageVersions,
    validate_chart,
    version_number,
)

REPOSITORY = "Nanofaas/nanofaas"


def digest(data):
    return "sha256:" + sha256(data).hexdigest()


def validate_version(root, tag):
    bom = yaml.safe_load((root / "bom.yaml").read_bytes())
    version = bom["version"]
    version_number(version)
    if tag != f"v{version}":
        raise ValueError("Tag and platform versions must agree")
    images = ImageVersions.read(root, version)
    if images.java != bom["sources"]["java"]["version"]:
        raise ValueError("Java image and BOM source versions disagree")
    validate_chart(root, version, images)
    return bom, images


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


def worker_images(report, worker):
    """Keep the original IDs for qualification, including the Rust profile."""
    for row in report["components"]:
        image = row["image"]
        if image is None:
            continue
        if image["status"] != "built" or not re.fullmatch("sha256:[a-f0-9]{64}", image["id"]):
            raise ValueError(f"Unverified image in {worker}")
        yield image["reference"], image["id"]


def image_name(reference):
    name = reference.removeprefix(REGISTRY + "/").rsplit(":", 1)[0]
    if not re.fullmatch("[a-z0-9]+(?:[._-][a-z0-9]+)*", name):
        raise ValueError(f"Invalid image name {name}")
    return name


def export_refs(root, report):
    """Select the original local tags to encrypt on a qualification worker."""
    if report["recipe"]["name"] == "release-rust":
        return []
    version = yaml.safe_load((root / "bom.yaml").read_bytes())["version"]
    images = ImageVersions.read(root, version)
    return [
        ref
        for ref, _ in worker_images(report, report["recipe"]["name"])
        if images.for_image(image_name(ref)) == version
    ]


def destinations(builds, tag, versions):
    """Build architecture tags first, then indexes and native aliases."""
    singles, indexes, aliases = {}, {}, {}
    reused, required = set(), set()
    for (arch, flavor), ids in builds.items():
        if flavor == "rust":
            continue
        suffix = "" if flavor == "default" else f"-{flavor}"
        for reference, image_id in ids.items():
            name = image_name(reference)
            published = f"v{versions.for_image(name)}"
            base = f"{DESTINATION}/{name}:{published}"
            if published != tag:
                reused.update((f"{base}-{arch}{suffix}", base + suffix))
                if flavor == "native":
                    reused.add(base)
                continue
            required.add(f"{arch}-{flavor}")
            ref = f"{base}-{arch}{suffix}"
            singles[ref] = {"id": image_id, "arch": arch}
            indexes.setdefault(base + suffix, {})[arch] = ref
            if flavor == "native":
                aliases[base] = base + suffix
    if any(set(members) != set(ARCHES) for members in indexes.values()) or len(
        set(singles) | set(indexes) | set(aliases)
    ) != len(singles) + len(indexes) + len(aliases):
        raise ValueError("Incomplete or overlapping publication targets")
    return {
        "images": singles,
        "indexes": indexes,
        "aliases": aliases,
        "reused": sorted(reused),
        "workers": sorted(required),
    }


def plan(root, reports, revision, tag, qualifications=()):
    if not re.fullmatch("[a-f0-9]{40}", revision):
        raise ValueError("Expected the full platform commit")
    bom, versions = validate_version(root, tag)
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
    builds, evidence = {}, {}
    for arch, flavor, raw, report, _ in verified_reports(root, reports, revision):
        worker = f"release-{arch}-{flavor}"
        predicate["reports"][worker] = digest(raw)
        ids = dict(worker_images(report, worker))
        builds[arch, flavor] = ids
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
    for path in qualifications:
        data = json.loads(path.read_bytes())
        key = data["architecture"], data["profile"]
        label = f"{key[0]}-{key[1].removeprefix('release-')}"
        if key not in evidence or label in predicate["qr"]:
            raise ValueError("Unexpected or duplicate qualification")
        predicate["qr"][label] = check_qualification(data, evidence[key])
    if (root / IMAGE_VERSIONS).exists():
        predicate["imageVersions"] = asdict(versions)
    return {**destinations(builds, tag, versions), "predicate": predicate}
