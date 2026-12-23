#!/usr/bin/env python3
"""Generate Helm values from a verified Java or Rust control-plane distribution."""

import argparse
import hashlib
import json
import re
from pathlib import Path, PurePosixPath


MODULE_ID = re.compile(r"[a-z0-9]+(?:-[a-z0-9]+)*")
SHA256 = re.compile(r"[0-9a-f]{64}")
DIGEST = re.compile(r"sha256:[0-9a-f]{64}")
MANIFEST = "control-plane/artifact-manifest.json"
BINARY = "control-plane/nanofaas-control-plane"


def unique_keys(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError(f"duplicate JSON key {key!r}")
        result[key] = value
    return result


def read_object(path, expected_digest=None):
    if path.is_symlink() or not path.is_file():
        raise ValueError(f"expected a regular file at {path}")
    data = path.read_bytes()
    if expected_digest is not None and hashlib.sha256(data).hexdigest() != expected_digest:
        raise ValueError(f"{path.name} does not match the distribution")
    obj = json.loads(data, object_pairs_hook=unique_keys)
    if not isinstance(obj, dict):
        raise ValueError(f"{path} must contain a JSON object")
    return obj


def selected_modules(manifest, key):
    modules = manifest.get(key)
    if not isinstance(modules, list):
        raise ValueError(f"{key} must be an array of module identities")
    for identity in modules:
        if not isinstance(identity, str):
            raise ValueError(f"{key} must contain string identities")
        name, separator, origin = identity.partition("@")
        if not MODULE_ID.fullmatch(name) or (separator and not origin.strip()):
            raise ValueError(f"invalid identity in {key}: {identity!r}")
    if len(set(modules)) != len(modules):
        raise ValueError(f"{key} contains duplicate identities")
    return modules


def check_module_sources(manifest, effective):
    sources = manifest.get("moduleSources")
    if not isinstance(sources, list):
        raise ValueError("moduleSources must be an array")
    identities = set()
    for source in sources:
        if not isinstance(source, dict):
            raise ValueError("each moduleSources entry must be an object")
        name, origin = source.get("id"), source.get("origin")
        if not isinstance(name, str) or not MODULE_ID.fullmatch(name):
            raise ValueError("moduleSources contains an invalid id")
        if not isinstance(origin, str) or not origin.strip():
            raise ValueError(f"moduleSources entry for {name} has no origin")
        for field in ("version", "revision"):
            if not isinstance(source.get(field), str) or not source[field].strip():
                raise ValueError(f"moduleSources entry for {name} has no {field}")
        identity = name if origin == "official" else f"{name}@{origin}"
        if identity in identities:
            raise ValueError(f"moduleSources contains duplicate identity {identity!r}")
        identities.add(identity)
    if identities != set(effective):
        raise ValueError("moduleSources identities must match effectiveModules exactly")


def module_capabilities(path, external):
    capabilities = read_object(path) if path is not None else {}
    if missing := external - capabilities.keys():
        raise ValueError(f"--module-capabilities needs an explicit entry for: {', '.join(sorted(missing))}")
    if extra := capabilities.keys() - external:
        raise ValueError(f"--module-capabilities references modules outside the external selection: {', '.join(sorted(extra))}")
    for identity, capability in capabilities.items():
        if not isinstance(capability, dict) or capability.keys() - {"p2pDiscovery", "schedulerStrategies"}:
            raise ValueError(f"invalid --module-capabilities entry for {identity!r}")
        if not isinstance(capability.get("p2pDiscovery", False), bool):
            raise ValueError(f"p2pDiscovery for {identity!r} must be a boolean")
        strategies = capability.get("schedulerStrategies", [])
        if (not isinstance(strategies, list)
                or any(not isinstance(strategy, str) or not strategy or strategy != strategy.strip()
                       for strategy in strategies)
                or len(set(strategies)) != len(strategies)):
            raise ValueError(f"schedulerStrategies for {identity!r} must be an array of unique strategy ids")
    return capabilities


def chart_values(sdk, repository, tag, modules, capabilities_path):
    if not re.fullmatch(r"(?:[^\s/@]+/)*[^\s/:@]+", repository) or "://" in repository:
        raise ValueError("--repository must name an image repository without a protocol, tag or digest")
    if not re.fullmatch(r"[\w][\w.-]{0,127}", tag, flags=re.ASCII):
        raise ValueError("--tag must be a valid image tag")
    capabilities = module_capabilities(capabilities_path, {name for name in modules if "@" in name})
    values = {"runtime": sdk, "image": {"repository": repository, "tag": tag}, "modules": modules}
    if capabilities:
        values["moduleCapabilities"] = capabilities
    return {"controlPlane": values}


def rust_manifest(artifact, files=None):
    if artifact.is_symlink():
        raise ValueError("Rust artifact directory cannot be a symlink")
    manifest = read_object(artifact / "artifact-manifest.json", files[MANIFEST] if files else None)
    if type(manifest.get("schemaVersion")) is not int or manifest["schemaVersion"] != 1 or "artifact" in manifest:
        raise ValueError("expected a schemaVersion 1 Rust control-plane manifest")
    requested = selected_modules(manifest, "requestedModules")
    effective = selected_modules(manifest, "effectiveModules")
    if set(requested) != set(effective):
        raise ValueError("effectiveModules must match requestedModules exactly")
    check_module_sources(manifest, effective)
    declared_digest = manifest.get("binarySha256")
    if not isinstance(declared_digest, str) or not SHA256.fullmatch(declared_digest):
        raise ValueError("binarySha256 must be a lowercase SHA-256 digest")
    path = artifact / "nanofaas-control-plane"
    if path.is_symlink() or not path.is_file():
        raise ValueError("expected a regular nanofaas-control-plane binary")
    with path.open("rb") as binary:
        actual_digest = hashlib.file_digest(binary, "sha256").hexdigest()
    if actual_digest != declared_digest or (files is not None and files[BINARY] != actual_digest):
        raise ValueError("binarySha256 does not match the nanofaas-control-plane binary")
    return manifest


def rust_modules(root, component, modules):
    rust = component.get("rust")
    if (component.get("artifact") != "control-plane/" or not isinstance(rust, dict)
            or rust.get("manifest") != MANIFEST):
        raise ValueError("invalid Rust artifact paths")
    entries = component.get("files")
    if not isinstance(entries, list):
        raise ValueError("missing Rust files")
    files = {}
    for entry in entries:
        if not isinstance(entry, dict):
            raise ValueError("invalid Rust file entry")
        name, digest = entry.get("path"), entry.get("sha256")
        if (not isinstance(name, str) or not name.startswith("control-plane/") or name in files
                or str(PurePosixPath(name)) != name or ".." in PurePosixPath(name).parts or "\\" in name
                or not isinstance(digest, str) or not SHA256.fullmatch(digest)):
            raise ValueError("invalid Rust file path or digest")
        files[name] = digest
    if not {MANIFEST, BINARY} <= files.keys():
        raise ValueError("Rust files must include the manifest and binary")
    manifest = rust_manifest(root / "control-plane", files)
    source = component.get("source")
    revision = manifest.get("sourceCommit")
    if (not isinstance(revision, str) or not re.fullmatch("[0-9a-f]{40}", revision)
            or not isinstance(source, dict) or source.get("revision") != revision):
        raise ValueError("invalid Rust source revision")
    target, lockfile = rust.get("target"), rust.get("lockfileSha256")
    if (rust.get("profile") not in ("dev", "release") or not isinstance(target, str)
            or not target.strip() or not isinstance(lockfile, str) or not SHA256.fullmatch(lockfile)):
        raise ValueError("invalid Rust build metadata")
    for key in ("sourceCommit", "binarySha256", "profile", "target", "lockfileSha256"):
        if rust.get(key) != manifest.get(key):
            raise ValueError(f"Rust {key} does not match the distribution")
    for row in manifest["moduleSources"]:
        if row["origin"] == "official":
            if row["revision"] != revision:
                raise ValueError("official module revision differs from the Rust source")
        elif not SHA256.fullmatch(row["revision"]):
            raise ValueError("expected an external Rust module source digest")
    effective = manifest["effectiveModules"]
    if sorted(modules) != sorted(name.partition("@")[0] for name in effective):
        raise ValueError("Rust module IDs do not match the manifest")
    return effective


def distribution_values(report_path: Path, capabilities_path: Path | None, expected_digest: str | None = None) -> dict:
    report = read_object(report_path, expected_digest)
    if type(report.get("schemaVersion")) is not int or report["schemaVersion"] != 2:
        raise ValueError("distribution.json must use schemaVersion 2")
    components = report.get("components")
    if not isinstance(components, list) or not all(isinstance(item, dict) for item in components):
        raise ValueError("components must be an array of objects")
    servers = [item for item in components if item.get("kind") == "control-plane"]
    if len(servers) != 1 or servers[0].get("name") != "control-plane":
        raise ValueError("expected exactly one control-plane component")
    component = servers[0]
    sdk, mode = component.get("sdk"), component.get("mode")
    if (sdk, mode) not in (("java", "jvm"), ("java", "native"), ("rust", "rust")):
        raise ValueError("unsupported control-plane sdk/mode")
    image = component.get("image")
    if (not isinstance(image, dict) or image.get("status") not in ("built", "published")
            or image.get("platforms") or not isinstance(image.get("reference"), str)):
        raise ValueError("expected a built or published single-platform control-plane image")
    fields = ("id", "digest") if image["status"] == "published" else ("id",)
    for field in fields:
        if not isinstance(image.get(field), str) or not DIGEST.fullmatch(image[field]):
            raise ValueError(f"invalid image {field}")
    repository, _, tag = image["reference"].rpartition(":")
    if report.get("tag", tag) != tag:
        raise ValueError("image tag differs from the distribution tag")
    if sdk == "rust":
        ids = report.get("modules")
        if not isinstance(ids, list) or not all(isinstance(name, str) for name in ids):
            raise ValueError("expected an array of Rust module IDs")
        modules = rust_modules(report_path.parent, component, ids)
    else:
        modules = selected_modules(report, "modules")
    for key in ("requestedModules", "effectiveModules"):
        if key in report and set(selected_modules(report, key)) != set(modules):
            raise ValueError(f"{key} must match the selected module identities")
    if "moduleSources" in report or (sdk == "java" and any("@" in name for name in modules)):
        check_module_sources(report, modules)
    return chart_values(sdk, repository, tag, modules, capabilities_path)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("report", type=Path)
    parser.add_argument("--module-capabilities", type=Path, help="JSON mapping for external module identities")
    parser.add_argument("--report-sha256", help="expected SHA-256 of the distribution report")
    parser.add_argument("--output", type=Path, help="write JSON to a new file instead of stdout")
    args = parser.parse_args()
    try:
        values = distribution_values(args.report, args.module_capabilities, args.report_sha256)
        rendered = json.dumps(values, indent=2)
        if args.output is None:
            print(rendered)
        else:
            with args.output.open("x", encoding="utf-8") as stream:
                stream.write(rendered + "\n")
    except (OSError, ValueError) as error:
        parser.exit(1, f"{parser.prog}: {error}\n")


if __name__ == "__main__":
    main()
