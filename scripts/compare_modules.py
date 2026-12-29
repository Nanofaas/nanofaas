"""Compare the official module contracts and local CLI selections."""
import argparse
from pathlib import Path
import subprocess

import yaml

from pinned_sources import verify_checkout


DEPENDENCY_FIELDS = ("requires.strong", "requires.oneOf", "requires.weak", "conflicts")
FIELDS = ("defaultEnabled", *DEPENDENCY_FIELDS, "cli")
PROFILES = ("cli-core", "cli-admin", "cli-offload")


def properties(path, *, trim_fields=True):
    result = {}
    for number, line in enumerate(path.read_text().splitlines(), 1):
        line = line.strip()
        if not line or line.startswith(("#", "!")):
            continue
        key, separator, value = line.partition("=")
        if trim_fields:
            key, value = key.strip(), value.strip()
        if not separator or not key or key in result:
            raise ValueError(f"{path}:{number}: malformed or duplicate property {key!r}")
        result[key] = value
    return result


def boolean(value, path, key):
    if value not in ("true", "false"):
        raise ValueError(f"{path}: {key} must be true or false")
    return value == "true"


def java_cli(path, enabled):
    if not enabled:
        if path.exists():
            raise ValueError(f"{path}: cli=false forbids cli.properties")
        return
    if not path.is_file():
        raise ValueError(f"{path.parent}: missing cli.properties")
    metadata = properties(path)
    if len(metadata) != 1 or not any(metadata.get(key) for key in ("command", "extension")):
        raise ValueError(f"{path}: invalid CLI contribution")


def inventory(root, role):
    directory = root / "platform/modules"
    modules = {}
    errors = []
    for path in sorted(directory.rglob("module.properties")):
        try:
            descriptor = properties(path, trim_fields=role == "java")
            module_id = descriptor.get("id")
            if not module_id:
                raise ValueError(f"{path}: missing module ID")
            if module_id in modules:
                raise ValueError(f"{path}: duplicate module ID {module_id}")
            fields = {"defaultEnabled": boolean(descriptor.get("defaultEnabled"), path, "defaultEnabled")}
            for key in DEPENDENCY_FIELDS:
                if key not in descriptor:
                    raise ValueError(f"{path}: missing {key}")
                # Each requires.oneOf value is one group of CSV alternatives.
                values = [part for part in descriptor[key].split(",") if part]
                normalized = [value.strip() for value in values]
                if role == "rust" and values != normalized:
                    raise ValueError(f"{path}: {key} contains whitespace around a module ID")
                normalized = [value for value in normalized if value]
                if len(normalized) != len(set(normalized)):
                    raise ValueError(f"{path}: {key} contains duplicate module IDs")
                fields[key] = tuple(sorted(normalized))
            fields["cli"] = boolean(descriptor.get("cli"), path, "cli")
            if role == "java":
                java_cli(path.with_name("cli.properties"), fields["cli"])
            modules[module_id] = fields
        except (OSError, ValueError) as exc:
            errors.append(f"{role}: {exc}")
    if not modules and not errors:
        errors.append(f"{role}: no module descriptors under {directory}")
    if not errors:
        for module_id, fields in sorted(modules.items()):
            for key in DEPENDENCY_FIELDS:
                for missing in sorted(set(fields[key]) - modules.keys()):
                    errors.append(f"{module_id}.{key}: {role} references unknown module {missing}")
    return modules, errors


def selections(root, role, modules):
    profiles = {}
    errors = []
    for profile in PROFILES:
        path = root / "recipes" / f"{profile}.yaml"
        try:
            recipe = yaml.safe_load(path.read_text())
            selected = recipe["controlPlane"]["modules"]
            if not isinstance(selected, list) or not all(isinstance(item, str) for item in selected):
                raise ValueError("controlPlane.modules must be a list of first-party module IDs")
            if len(set(selected)) != len(selected):
                raise ValueError("duplicate module in controlPlane.modules")
            if profile == "cli-core" and selected:
                raise ValueError("expected an empty controlPlane.modules selection")
            if missing := sorted(set(selected) - modules.keys()):
                raise ValueError(f"unknown modules: {', '.join(missing)}")
            profiles[profile] = tuple(sorted(selected))
        except (KeyError, OSError, TypeError, ValueError, yaml.YAMLError) as exc:
            errors.append(f"{profile}: {role}: {exc}")
    if not errors:
        covered = set().union(*profiles.values())
        if missing := sorted(module_id for module_id, fields in modules.items()
                             if fields["cli"] and module_id not in covered):
            errors.append(f"{role}: active CLI contributions missing from profiles: {', '.join(missing)}")
    return profiles, errors


def compare_modules(java: Path, rust: Path) -> list[str]:
    java_modules, java_errors = inventory(java, "java")
    rust_modules, rust_errors = inventory(rust, "rust")
    if java_errors or rust_errors:
        return sorted(java_errors + rust_errors)

    differences = []
    for module_id in sorted(java_modules.keys() | rust_modules.keys()):
        if module_id not in java_modules:
            differences.append(f"{module_id}: missing from Java")
        elif module_id not in rust_modules:
            differences.append(f"{module_id}: missing from Rust")
        else:
            for key in sorted(FIELDS):
                java_value = java_modules[module_id][key]
                rust_value = rust_modules[module_id][key]
                if java_value != rust_value:
                    differences.append(f"{module_id}.{key}: Java={java_value!r}, Rust={rust_value!r}")

    java_profiles, java_errors = selections(java, "java", java_modules)
    rust_profiles, rust_errors = selections(rust, "rust", rust_modules)
    differences.extend(java_errors + rust_errors)
    for profile in java_profiles.keys() & rust_profiles.keys():
        if java_profiles[profile] != rust_profiles[profile]:
            differences.append(f"{profile}: Java={java_profiles[profile]!r}, Rust={rust_profiles[profile]!r}")
    return sorted(differences)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", required=True, type=Path)
    parser.add_argument("--rust", required=True, type=Path)
    parser.add_argument("--bom", type=Path, help="Require clean checkouts at the revisions in this BOM")
    args = parser.parse_args()
    if args.bom:
        try:
            pins = yaml.safe_load(args.bom.read_text())["sources"]
            verify_checkout(args.java, pins["java"])
            verify_checkout(args.rust, pins["rust"])
        except (KeyError, OSError, TypeError, ValueError, yaml.YAMLError, subprocess.CalledProcessError) as exc:
            parser.exit(1, f"{exc}\n")

    differences = compare_modules(args.java, args.rust)
    if differences:
        parser.exit(1, "\n".join(differences) + "\n")


if __name__ == "__main__":
    main()
