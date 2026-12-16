#!/usr/bin/env python3
"""Generate Helm values from a Rust control-plane artifact manifest."""

import argparse
import hashlib
import json
import re
from pathlib import Path


MODULE_ID = re.compile(r"[a-z0-9]+(?:-[a-z0-9]+)*")
SHA256 = re.compile(r"[0-9a-f]{64}")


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
    external = set()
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
        identity = name
        if origin != "official":
            identity = f"{name}@{origin}"
            external.add(identity)
        if identity in identities:
            raise ValueError(f"moduleSources contains duplicate identity {identity!r}")
        identities.add(identity)
    if identities != set(effective):
        raise ValueError("moduleSources identities must match effectiveModules exactly")
    return external


def module_capabilities(path, external):
    capabilities = json.loads(path.read_text(encoding="utf-8")) if path is not None else {}
    if not isinstance(capabilities, dict):
        raise ValueError("--module-capabilities must be a JSON object keyed by external module identity")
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


def chart_values(artifact, repository, tag, capabilities_path):
    manifest_path = artifact / "artifact-manifest.json"
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    if not isinstance(manifest, dict) or type(manifest.get("schemaVersion")) is not int or manifest["schemaVersion"] != 1:
        raise ValueError("artifact-manifest.json must use schemaVersion 1")
    requested = selected_modules(manifest, "requestedModules")
    effective = selected_modules(manifest, "effectiveModules")
    if set(requested) != set(effective):
        raise ValueError("effectiveModules must match requestedModules exactly")
    external = check_module_sources(manifest, effective)
    declared_digest = manifest.get("binarySha256")
    if not isinstance(declared_digest, str) or not SHA256.fullmatch(declared_digest):
        raise ValueError("binarySha256 must be a lowercase SHA-256 digest")
    with (artifact / "nanofaas-control-plane").open("rb") as binary:
        actual_digest = hashlib.file_digest(binary, "sha256").hexdigest()
    if actual_digest != declared_digest:
        raise ValueError("binarySha256 does not match the nanofaas-control-plane binary")
    capabilities = module_capabilities(capabilities_path, external)
    values = {"runtime": "rust", "image": {"repository": repository, "tag": tag}, "modules": effective}
    if capabilities:
        values["moduleCapabilities"] = capabilities
    return {"controlPlane": values}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("artifact_dir", type=Path)
    parser.add_argument("--repository", required=True, help="image repository without a tag")
    parser.add_argument("--tag", required=True, help="image tag")
    parser.add_argument("--module-capabilities", type=Path, help="JSON mapping for external module identities")
    args = parser.parse_args()
    if not re.fullmatch(r"(?:[^\s/@]+/)*[^\s/:@]+", args.repository) or "://" in args.repository:
        parser.error("--repository must name an image repository without a protocol, tag or digest")
    if not re.fullmatch(r"[\w][\w.-]{0,127}", args.tag, flags=re.ASCII):
        parser.error("--tag must be a valid image tag")
    try:
        values = chart_values(args.artifact_dir, args.repository, args.tag, args.module_capabilities)
    except (OSError, ValueError) as error:
        parser.exit(1, f"{parser.prog}: {error}\n")
    print(json.dumps(values, indent=2))


if __name__ == "__main__":
    main()
