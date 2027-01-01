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
from .proofs import PUBLIC_KEY, check_key, save, sign
from .registry import pinned, publish
from .versions import CHART, prepare


def promote(args):
    confirmed = args.confirm is not None
    if confirmed:
        if args.confirm != args.tag or not args.key or not args.key.is_file():
            raise ValueError("Publication requires --confirm matching --tag and a signing --key")
        check_key(args.key)
        for tool in ("syft", "helm", "gpg", "docker"):
            if not shutil.which(tool):
                raise ValueError(f"Missing tool {tool}")
    args.output.mkdir(parents=True)
    with TemporaryDirectory() as tmp:
        work = Path(tmp).resolve()
        targets, artifacts = fetch_plan(work, args.tag, args.run, args.qualification)
        output = args.output.resolve()
        save(output / "plan.json", targets)
        if not confirmed:
            print("Plan only. No images loaded or published.")
            return
        if args.plan_sha256 and digest((output / "plan.json").read_bytes())[7:] != args.plan_sha256:
            raise ValueError("The qualification changed after the plan was reviewed")
        load_workers(work, targets, artifacts)
        for worker in targets["predicate"]["reports"]:
            (output / worker).mkdir()
            shutil.copyfile(work / worker / "distribution.json", output / worker / "distribution.json")
        shutil.copyfile(work / "inputs/bom.yaml", output / "bom.yaml")
        shutil.copyfile(PUBLIC_KEY, output / "cosign.pub")
        digests = publish(targets)
        save(output / "digests.json", digests)
        sign(targets, digests, output, args.key)
        control = f"{DESTINATION}/control-plane:{args.tag}"
        stage_chart(
            output / "charts",
            args.tag[1:],
            pinned(control, digests[control]),
            chart_root=work / "inputs" / CHART,
        )
        checksums = [
            f"{digest(p.read_bytes())[7:]}  {p.relative_to(output)}\n"
            for p in sorted(output.rglob("*"))
            if p.is_file()
        ]
        (output / "SHA256SUMS").write_text("".join(checksums))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="action", required=True)
    bump = commands.add_parser("prepare", help="Update one checkout, without committing or tagging")
    bump.add_argument("target", choices=("java", "rust", "platform"))
    bump.add_argument("version", help="X.Y.Z")
    bump.add_argument("--root", type=Path, default=Path.cwd())
    bump.add_argument("--java", type=Path)
    bump.add_argument("--rust", type=Path)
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
            if args.target != "java" and not args.java or args.target == "platform" and not args.rust:
                parser.error("Rust needs --java. Platform needs both --java and --rust.")
            for path in prepare(args.target, args.root.resolve(), args.version, args.java, args.rust):
                print(path)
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
