"""Check a local release assembly or the distinct migration sample on its worker."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess

import yaml


def inspect_image(ref):
    raw = subprocess.check_output(["docker", "image", "inspect", "--", ref], timeout=60)
    image, = json.loads(raw)
    return image


def check_pin(source, pin, name):
    if (source.get("revision") != pin["rev"] or source.get("origin") != pin["git"]
            or source.get("version") != pin["version"] or source.get("dirty") is not False):
        raise ValueError(f"{name} source differs from the BOM")


def check_files(output, row, directory):
    files = row["files"]
    if row["artifact"] != directory or not isinstance(files, list) or bool(files) != bool(directory):
        raise ValueError(f"Unexpected artifact layout for {row['name']}")
    if not directory:
        return
    seen = set()
    for entry in files:
        relative = entry["path"]
        path = output / relative
        if (not relative.startswith(directory) or relative in seen or path.resolve() != path
                or not path.is_file() or path.relative_to(output).as_posix() != relative):
            raise ValueError(f"Invalid staged file {relative}")
        with path.open("rb") as stream:
            if hashlib.file_digest(stream, "sha256").hexdigest() != entry["sha256"]:
                raise ValueError(f"Checksum mismatch for {relative}")
        seen.add(relative)
    executable = {"native": "application", "rust": "nanofaas-control-plane"}.get(row["mode"], "app.jar")
    if directory + executable not in seen:
        raise ValueError(f"Missing {directory}{executable}")
    staged = {path.relative_to(output).as_posix() for path in (output / directory).rglob("*")
              if path.is_symlink() or not path.is_dir()}
    if staged != seen:
        raise ValueError(f"Artifact inventory mismatch in {directory}: {sorted(staged ^ seen)}")


def verify_release(root, revision, arch, flavor, registry, tag, inspect=inspect_image, *, output=None, loaded=None):
    root = root.resolve()
    pins = yaml.safe_load((root / "bom.yaml").read_bytes())["sources"]
    if flavor == "migration-sample":
        name = flavor
        raw = (root / "tests/fixtures/migration-sample.yaml").read_bytes()
    else:
        name = f"release-{flavor}"
        raw = (root / "recipes/release" / f"{flavor}.yaml").read_bytes()
    profile = yaml.safe_load(raw)
    output = output or root / "build/recipes-by-architecture" / arch / name
    path = output / "distribution.json"
    if path.resolve() != path:
        raise ValueError(f"Unexpected report path {path}")
    report = json.loads(path.read_bytes())
    recipe = {"name": name, "schemaVersion": 3, "sha256": hashlib.sha256(raw).hexdigest()}
    if (report["schemaVersion"] != 2 or report["recipe"] != recipe
            or report["source"]["revision"] != revision or report["source"]["dirty"] is not False
            or (report["architecture"], report["registry"], report["tag"]) != (arch, registry, tag)
            or sorted(report["modules"]) != sorted(profile["controlPlane"]["modules"])):
        raise ValueError(f"Wrong release identity in {path}")

    control = profile["controlPlane"]
    owner = "rust" if control["build"]["mode"] == "rust" else "java"
    expected = {("control-plane", "control-plane", owner): control}
    for kind in ("function", "service"):
        for item in profile.get(kind + "s", []):
            key = kind, item["name"], item["sdk"]
            if key in expected:
                raise ValueError(f"Duplicate selection {key}")
            expected[key] = item

    refs = set()
    for row in report["components"]:
        kind, name, sdk = row["kind"], row["name"], row["sdk"]
        key = kind, name, sdk
        item = expected.pop(key, None)
        if item is None:
            raise ValueError(f"Unexpected or duplicate component {key}")
        build = item.get("build", {})
        mode = build.get("mode", "container")
        if row["mode"] != mode:
            raise ValueError(f"Build mode mismatch for {key}")
        if mode == "native":
            policy = dict(build["native"], builder=build["builder"])
            if any(row["native"].get(k) != v for k, v in policy.items()):
                raise ValueError(f"Native build mismatch for {key}")

        directory = None
        if kind == "control-plane":
            check_pin(row["source"], pins[owner], name)
            if row.get("variant") != build.get("variant"):
                raise ValueError("Wrong control-plane variant")
            if mode == "rust":
                rust = row["rust"]
                target = {"arm64": "aarch64", "amd64": "x86_64"}[arch] + "-unknown-linux-gnu"
                binary = next((f["sha256"] for f in row["files"]
                               if f["path"] == "control-plane/nanofaas-control-plane"), None)
                if (rust.get("profile") != build["profile"] or rust.get("target") != target
                        or rust.get("sourceCommit") != pins[owner]["rev"]
                        or rust.get("binarySha256") != binary):
                    raise ValueError("Wrong Rust build metadata")
            else:
                # The JVM release recipes select C2, including the migration sample.
                tier = "c2" if mode == "jvm" else str(build["native"]["optimization"])
                if row.get("optimization") != tier:
                    raise ValueError("Wrong control-plane optimization")
            directory = "control-plane/"
        elif "sdkEntry" in item:
            check_pin(row["source"], pins["sdks"], name)
            if row["source"].get("subdir") != "runtimes/watchdog":
                raise ValueError("Wrong watchdog SDK entry")
        else:
            check_pin(row["source"], pins["functions"], name)
            check_pin(row["sdkSource"], pins["sdks"], sdk)
            if mode != "container":
                directory = f"{kind}s/{sdk}/{name}/"
        check_files(output, row, directory)

        image = row["image"]
        if "container" not in item:
            if image is not None:
                raise ValueError(f"Unexpected image for {key}")
            continue
        ref = f"{registry}/{item['container']['image']}:{tag}"
        if (ref in refs or not image or image["status"] != "built" or image["reference"] != ref
                or not re.fullmatch(r"sha256:[a-f0-9]{64}", image["id"])):
            raise ValueError(f"Invalid image for {ref}")
        # Qualification inspects every image. Promotion only loads the selected subset.
        if loaded is None or ref in loaded:
            local = inspect(ref)
            if (local["Id"], local["Os"], local["Architecture"]) != (image["id"], "linux", arch):
                raise ValueError(f"Image ID or platform mismatch for {ref}")
        refs.add(ref)
    if expected:
        raise ValueError(f"Missing components {list(expected)}")
    return refs


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("arch", choices=("amd64", "arm64"))
    parser.add_argument("flavor", choices=("default", "jvm", "native", "rust", "migration-sample"))
    parser.add_argument("--registry", required=True)
    parser.add_argument("--tag", required=True)
    parser.add_argument("--checkout", type=Path, default=Path.cwd())
    args = parser.parse_args()
    root = args.checkout.resolve()
    try:
        if subprocess.check_output(["git", "status", "--porcelain"], cwd=root):
            raise ValueError(f"Expected clean platform checkout at {root}")
        revision = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=root, text=True).strip()
        refs = verify_release(root, revision, args.arch, args.flavor, args.registry, args.tag)
    except (OSError, ValueError, KeyError, TypeError, subprocess.SubprocessError) as error:
        parser.error(str(error))
    print(f"Verified {len(refs)} local linux/{args.arch} images for {args.flavor} at {revision}")


if __name__ == "__main__":
    main()
