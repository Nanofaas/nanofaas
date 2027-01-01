"""Stage a release for the public Helm repository. Never publish from this command."""

import argparse
import hashlib
from pathlib import Path
import re
import shutil
import subprocess
from tempfile import TemporaryDirectory

import yaml


CHART = Path(__file__).resolve().parents[1] / "deploy/helm/nanofaas"
URL = "https://nanofaas.github.io/charts"


def stage_chart(destination: Path, version: str, image: str, *, chart_root=CHART) -> Path:
    if not re.fullmatch(r"(?:0|[1-9][0-9]*)(?:\.(?:0|[1-9][0-9]*)){2}", version):
        raise ValueError("Expected an explicit stable chart version")
    if not re.fullmatch(r"[a-z0-9.-]+(?:/[a-z0-9._-]+)+@sha256:[a-f0-9]{64}", image):
        raise ValueError("Expected a control-plane repository pinned by sha256")
    archive = destination / f"nanofaas-{version}.tgz"
    index = destination / "index.yaml"
    entries = yaml.safe_load(index.read_text())["entries"]["nanofaas"] if index.exists() else []
    if archive.exists() or any(item["version"] == version for item in entries):
        raise ValueError(f"Chart {version} already exists")
    for item in entries:
        previous = destination / f"nanofaas-{item['version']}.tgz"
        if hashlib.sha256(previous.read_bytes()).hexdigest() != item["digest"]:
            raise ValueError(f"Modified archive {previous.name}")
    destination.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory(dir=destination) as tmp:
        stage = Path(tmp)
        chart = shutil.copytree(chart_root, stage / "nanofaas")
        metadata = yaml.safe_load((chart / "Chart.yaml").read_text())
        locked = yaml.safe_load((chart / "Chart.lock").read_text())["dependencies"]
        if locked != [{k: d[k] for k in ("name", "version", "repository")} for d in metadata["dependencies"]]:
            raise ValueError("Chart.lock and Chart.yaml disagree")
        if {p.name for p in (chart / "charts").iterdir()} != {
            f"{d['name']}-{d['version']}.tgz" for d in locked
        }:
            raise ValueError("Expected exactly the vendored Chart.lock dependencies")
        values = chart / "values.yaml"
        config = yaml.safe_load(values.read_text())
        repo, digest = image.split("@")
        config["controlPlane"]["image"].update(repository=repo, tag=f"v{metadata['appVersion']}@{digest}")
        config["demos"]["enabled"] = False
        config["prometheus"]["create"] = False
        values.write_text(yaml.safe_dump(config, sort_keys=False))
        subprocess.run(["helm", "lint", chart], check=True)
        subprocess.run(["helm", "package", chart, "--version", version, "-d", stage], check=True)
        package = stage / archive.name
        subprocess.run(["helm", "template", "verify", package], stdout=subprocess.DEVNULL, check=True)
        args = ["helm", "repo", "index", stage, "--url", URL]
        if index.exists():
            args.extend(["--merge", index])
        subprocess.run(args, check=True)
        archive.hardlink_to(package)
        (stage / "index.yaml").replace(index)
    return archive


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("destination", type=Path)
    parser.add_argument("--version", required=True)
    parser.add_argument("--image", required=True)
    args = parser.parse_args()
    print(stage_chart(args.destination, args.version, args.image))
