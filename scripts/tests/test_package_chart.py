"""Exercise Helm itself, without publishing or talking to a cluster."""

import hashlib
from pathlib import Path
import subprocess
import sys
import tarfile

import pytest
import yaml

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from package_chart import stage_chart

IMAGE = "ghcr.io/example/control-plane@sha256:" + "a" * 64


def test_chart_repository(tmp_path):
    archive = stage_chart(tmp_path, "0.24.0", IMAGE)
    initial = archive.read_bytes()
    with tarfile.open(archive) as package:
        members = package.getnames()
        for name in ("kube-state-metrics", "prometheus-adapter"):
            assert f"nanofaas/charts/{name}/Chart.yaml" in members
    rendered = subprocess.check_output(["helm", "template", "smoke", archive], text=True)
    images = [line.strip() for line in rendered.splitlines() if line.strip().startswith("image:")]
    assert images == [f'image: "{IMAGE.replace("@", ":v0.24.0@")}"']
    with pytest.raises(ValueError, match="already"):
        stage_chart(tmp_path, "0.24.0", IMAGE)
    stage_chart(tmp_path, "0.24.1", IMAGE)
    assert archive.read_bytes() == initial
    entries = yaml.safe_load((tmp_path / "index.yaml").read_text())["entries"]["nanofaas"]
    assert {e["version"] for e in entries} == {"0.24.0", "0.24.1"}
    assert all(e["appVersion"] == "0.24.0" for e in entries)
    old = next(e for e in entries if e["version"] == "0.24.0")
    assert old["digest"] == hashlib.sha256(initial).hexdigest()
    assert old["urls"] == ["https://nanofaas.github.io/charts/" + archive.name]


@pytest.mark.parametrize("version,image", [("latest", IMAGE), ("0.24.0", "example/control-plane:latest")])
def test_unpinned_chart_is_rejected(tmp_path, version, image):
    with pytest.raises(ValueError):
        stage_chart(tmp_path, version, image)
    assert not list(tmp_path.iterdir())
