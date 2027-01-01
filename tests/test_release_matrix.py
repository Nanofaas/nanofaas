"""Cross-worker checks use reports only. Each worker verifies its own Docker daemon."""
from hashlib import sha256
import json
from pathlib import Path
import sys

import pytest
import yaml

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "scripts"))


@pytest.fixture
def reports(tmp_path):
    version = yaml.safe_load((ROOT / "bom.yaml").read_text())["sources"]["java"]["version"]
    for arch in ("amd64", "arm64"):
        for flavor in ("default", "jvm", "native", "rust"):
            recipe = (ROOT / f"recipes/release/{flavor}.yaml").read_bytes()
            profile = yaml.safe_load(recipe)
            tag = f"v{version}-{arch}" + (f"-{flavor}" if flavor != "default" else "")
            registry = "127.0.0.1:5000/nanofaas"
            rows = []
            for item in [profile["controlPlane"], *profile["functions"], *profile.get("services", [])]:
                image = None
                if "container" in item:
                    reference = f"{registry}/{item['container']['image']}:{tag}"
                    image = {"reference": reference, "status": "built",
                             "id": "sha256:" + sha256(reference.encode()).hexdigest()}
                rows.append({"image": image})
            report = {"schemaVersion": 2, "tag": tag, "registry": registry, "architecture": arch,
                      "source": {"revision": "a" * 40, "dirty": False}, "components": rows,
                      "recipe": {"sha256": sha256(recipe).hexdigest(), "schemaVersion": 3,
                                 "name": profile["name"]}}
            folder = tmp_path / f"release-{arch}-{flavor}"
            folder.mkdir()
            (folder / "distribution.json").write_text(json.dumps(report))
    return tmp_path


def test_eight_worker_reports(reports):
    from check_release_matrix import verify_matrix
    assert len(verify_matrix(ROOT, reports, "a" * 40)) == 112


@pytest.mark.parametrize("change", ["missing", "sample", "revision", "arch", "duplicate", "tag", "recipe"])
def test_reject_incomplete_or_substituted_results(reports, change):
    from check_release_matrix import verify_matrix
    path = reports / "release-arm64-default/distribution.json"
    data = json.loads(path.read_text())
    if change == "missing":
        path.unlink()
    else:
        if change == "sample":
            data["recipe"]["name"] = "migration-sample"
        elif change == "revision":
            data["source"]["revision"] = "b" * 40
        elif change == "arch":
            data["architecture"] = "amd64"
        elif change == "duplicate":
            data["components"][1] = data["components"][2]
        elif change == "tag":
            data["tag"] = "other"
        elif change == "recipe":
            data["recipe"]["sha256"] = "c" * 64
        path.write_text(json.dumps(data))
    with pytest.raises(ValueError, match="arm64-default"):
        verify_matrix(ROOT, reports, "a" * 40)
