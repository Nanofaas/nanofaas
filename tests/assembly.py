"""Run explicitly after the four platform builds. No build or registry writes."""
from hashlib import sha256
import json
from pathlib import Path
import subprocess

import pytest
import yaml

ROOT = Path(__file__).resolve().parents[1]
PINS = yaml.safe_load((ROOT / "bom.yaml").read_text())["sources"]


@pytest.mark.parametrize("role,recipe", [
    ("java", "core-java"), ("rust", "core-rust"),
    ("java", "local-demo"), ("rust", "local-demo-rust"),
])
def test_reports(role, recipe):
    demo = recipe.startswith("local-demo")
    output = ROOT / "build/recipes" / recipe
    report = json.loads((output / "distribution.json").read_text())
    assert report["source"]["revision"] == subprocess.check_output(
        ["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()
    assert report["source"]["dirty"] is False
    assert report["recipe"]["sha256"] == sha256((ROOT / f"recipes/{recipe}.yaml").read_bytes()).hexdigest()
    assert sorted(report["modules"]) == (["async-queue", "container-deployment-provider"] if demo else [])
    expected = [("control-plane", "control-plane", role)]
    if demo:
        expected.extend(("function", "word-stats", sdk) for sdk in ("java-lite", "python"))
    else:
        expected.append(("cli", "nanofaas-cli", role))
    assert [(c["kind"], c["name"], c["sdk"]) for c in report["components"]] == expected
    for component in report["components"]:
        function = component["kind"] == "function"
        inputs = [("source", "functions" if function else role)]
        if function:
            inputs.append(("sdkSource", "sdks"))
        for key, repo in inputs:
            source = component[key]
            assert source["origin"] == PINS[repo]["git"]
            assert source["revision"] == PINS[repo]["rev"]
            assert source["version"] == PINS[repo]["version"]
            assert source["dirty"] is False
        files = component["files"]
        assert bool(files) == (component["sdk"] != "python")
        for record in files:
            path = output / record["path"]
            assert path.resolve().is_relative_to(output.resolve()) and not path.is_symlink()
            assert sha256(path.read_bytes()).hexdigest() == record["sha256"]
        image = component["image"]
        if demo:
            assert image["status"] == "built"
            assert subprocess.check_output(["docker", "image", "inspect", "--format", "{{.Id}}",
                                            image["reference"]], text=True).strip() == image["id"]
        else:
            assert image is None


def test_rust_recipe_image_arguments(tmp_path):
    recipe = yaml.safe_load((ROOT / "recipes/local-demo-rust.yaml").read_text())
    output = ROOT / "build/recipes/local-demo-rust"
    report = json.loads((output / "distribution.json").read_text())
    server, = (c for c in report["components"] if c["kind"] == "control-plane")
    image = server["image"]["id"]
    inspected, = json.loads(subprocess.check_output(["docker", "image", "inspect", image]))
    assert inspected["Id"] == image
    config = inspected["Config"]
    assert config["Entrypoint"] == ["/bin/nanofaas"]
    assert config["Cmd"] == ["@/app/launch-args.json"]
    container = subprocess.check_output(["docker", "create", image], text=True).strip()
    try:
        embedded = tmp_path / "launch-args.json"
        subprocess.run(["docker", "cp", f"{container}:/app/launch-args.json", embedded], check=True)
        assert json.loads(embedded.read_bytes()) == recipe["controlPlane"]["args"]
    finally:
        subprocess.run(["docker", "rm", container], check=True)
    subprocess.run(["docker", "run", "--rm", image, "--help"], check=True, timeout=30)
