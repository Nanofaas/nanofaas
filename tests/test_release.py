"""The Java release matrix frozen before the catalog split (NanoLab e1d5584b)."""
from pathlib import Path

import pytest
import yaml


ROOT = Path(__file__).resolve().parents[1]
COMMON = {"json-transform", "qr-code", "roman-numeral", "word-stats"}
HANDLERS = COMMON | {"handler-envelope"}
JAVA = HANDLERS | {"figlet", "binary-envelope"}
DEFAULT = {
    "bash": HANDLERS | {"figlet"},
    "go": HANDLERS,
    "javascript": HANDLERS,
    "python": HANDLERS | {"mlimage"},
    "rust": COMMON | {"one-shot-" + name for name in
                      ("arithmetic", "matrix", "memory", "mixed", "sort", "workload")},
}


def test_migration_sample():
    default = yaml.safe_load((ROOT / "recipes/release/default.yaml").read_bytes())
    sample = yaml.safe_load((ROOT / "tests/fixtures/migration-sample.yaml").read_bytes())
    functions = [item for item in default["functions"] if item["name"] == "word-stats"]
    assert len(functions) == 5 and {item["sdk"] for item in functions} == set(DEFAULT)
    assert sample == {**default, "name": "migration-sample", "functions": functions}


@pytest.mark.parametrize("flavor,expected,count", [
    ("default", DEFAULT, 33),
    ("jvm", {"java": JAVA}, 9),
    ("native", {"java": JAVA, "java-lite": COMMON - {"qr-code"}}, 12),
])
def test_release_inventory(flavor, expected, count):
    profile = yaml.safe_load((ROOT / "recipes/release" / f"{flavor}.yaml").read_bytes())
    assert profile["schemaVersion"] == 3 and profile["name"] == f"release-{flavor}"
    control = profile["controlPlane"]
    assert ("container" in control) == (flavor != "default")
    assert {(f["sdk"], f["name"]) for f in profile["functions"]} == {
        (sdk, name) for sdk, names in expected.items() for name in names
    }
    service, = profile["services"]
    if flavor == "default":
        assert service == {"sdk": "dockerfile", "sdkEntry": "bash", "name": "watchdog",
                           "container": {"image": "watchdog"}}
    else:
        assert (service["sdk"], service["name"]) == ("java", "warm-echo")
        assert control["container"]["image"] == "control-plane"
    components = [*profile["functions"], service]
    for item in components:
        if item["sdk"] != "dockerfile":
            assert item["container"]["image"] == f"{item['sdk']}-{item['name']}"
    images = [item["container"]["image"] for item in [control, *components] if "container" in item]
    assert len(images) == len(set(images)) == count
    for item in [control, *components]:
        mode = item.get("build", {}).get("mode", "container")
        if flavor == "native":
            assert mode == "native" and item["build"]["builder"] == "container"
        elif flavor == "jvm" or item is control:
            assert mode == "jvm"
        else:
            assert mode == "container"
