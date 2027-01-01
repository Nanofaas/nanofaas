"""Prepare a version, plan offline, or promote a successful qualification run."""

import argparse
import json
import shutil
import subprocess
from pathlib import Path
from tempfile import TemporaryDirectory

import yaml

from scripts.package_chart import stage_chart

from .artifacts import fetch_plan, load_workers
from .plan import DESTINATION, digest, plan
from .prepare import prepare
from .proofs import PUBLIC_KEY, check_key, save, sign, verified_index
from .registry import pinned, publish
from .versions import CHART, IMAGE_VERSIONS


def publish_images(work, targets, artifacts, output, key):
    tag = targets["predicate"]["version"]
    java = targets["predicate"].get("imageVersions", {}).get("java", tag[1:])
    control = f"{DESTINATION}/control-plane:v{java}"
    previous = verified_index(control) if control in targets["reused"] else None
    digests = {}
    if targets["images"]:
        if not key or not key.is_file():
            raise ValueError("Image publication requires a signing --key")
        check_key(key)
        for tool in ("syft", "gpg"):
            if not shutil.which(tool):
                raise ValueError(f"Missing tool {tool}")
        load_workers(work, targets, artifacts)
        digests = publish(targets)
    save(output / "digests.json", digests)
    if digests:
        sign(targets, digests, output, key)
    return pinned(control, previous or digests[control])


def save_evidence(work, targets, output, image):
    for worker in targets["predicate"]["reports"]:
        (output / worker).mkdir()
        shutil.copyfile(work / worker / "distribution.json", output / worker / "distribution.json")
    inputs = work / "inputs"
    shutil.copyfile(inputs / "bom.yaml", output / "bom.yaml")
    if (inputs / IMAGE_VERSIONS).exists():
        shutil.copyfile(inputs / IMAGE_VERSIONS, output / "images.yaml")
    shutil.copyfile(PUBLIC_KEY, output / "cosign.pub")
    stage_chart(output / "charts", targets["predicate"]["version"][1:], image, chart_root=inputs / CHART)
    checksums = [
        f"{digest(p.read_bytes())[7:]}  {p.relative_to(output)}\n"
        for p in sorted(output.rglob("*"))
        if p.is_file()
    ]
    (output / "SHA256SUMS").write_text("".join(checksums))


def promote(args):
    if args.confirm is not None and args.confirm != args.tag:
        raise ValueError("Publication requires --confirm matching --tag")
    args.output.mkdir(parents=True)
    with TemporaryDirectory() as tmp:
        work = Path(tmp).resolve()
        targets, artifacts = fetch_plan(work, args.tag, args.run, args.qualification)
        output = args.output.resolve()
        save(output / "plan.json", targets)
        if args.confirm is None:
            print("Plan only. No images loaded or published.")
            return
        if args.plan_sha256 and digest((output / "plan.json").read_bytes())[7:] != args.plan_sha256:
            raise ValueError("The qualification changed after the plan was reviewed")
        for tool in ("docker", "helm", "cosign"):
            if not shutil.which(tool):
                raise ValueError(f"Missing tool {tool}")
        image = publish_images(work, targets, artifacts, output, args.key)
        save_evidence(work, targets, output, image)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="action", required=True)
    prep = commands.add_parser("prepare", help="Compute the next release from clean checkouts")
    prep.add_argument("--version", help="Explicit X.Y.Z instead of the next minor")
    prep.add_argument("--apply", action="store_true", help="Write the proposed edits without committing")
    prep.add_argument("--root", type=Path, default=Path.cwd())
    roles = ("java", "rust", "functions", "sdks")
    for role in roles:
        prep.add_argument("--" + role, type=Path, help=f"Clean {role} checkout (default: keep the BOM pin)")
    offline = commands.add_parser("plan", help="Validate a local matrix against trusted inputs")
    offline.add_argument("--root", type=Path, default=Path.cwd())
    offline.add_argument("--reports", type=Path, required=True)
    offline.add_argument("--revision", required=True)
    online = commands.add_parser(
        "promote", help="Download and plan. Only --confirm vX.Y.Z enables publication"
    )
    online.add_argument("--run", type=int, required=True, help="Qualification run ID")
    online.add_argument("--output", type=Path, required=True, help="New evidence directory")
    online.add_argument("--confirm")
    online.add_argument("--plan-sha256", help="Require a byte-for-byte match with the reviewed plan")
    online.add_argument("--key", type=Path)
    for cmd in (offline, online):
        cmd.add_argument("--tag", required=True)
        cmd.add_argument(
            "--qualification", type=Path, action="append", default=[], help="Optional trusted NanoLab JSON"
        )
    args = parser.parse_args()
    try:
        if args.action == "prepare":
            sources = {role: getattr(args, role) for role in roles if getattr(args, role)}
            print(json.dumps(prepare(args.root, sources, args.version, apply=args.apply), indent=2))
        elif args.action == "plan":
            print(
                json.dumps(
                    plan(args.root, args.reports, args.revision, args.tag, args.qualification), indent=2
                )
            )
        else:
            promote(args)
    except (
        ValueError,
        KeyError,
        TypeError,
        OSError,
        RuntimeError,
        subprocess.SubprocessError,
        yaml.YAMLError,
    ) as exc:
        parser.error(str(exc))


if __name__ == "__main__":
    main()
