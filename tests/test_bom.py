from pathlib import Path
import re

import yaml


ROOT = Path(__file__).resolve().parents[1]


def read(path):
    return yaml.safe_load((ROOT / path).read_text())


def test_pin():
    bom = read("bom.yaml")
    assert set(bom["sources"]) == {"java", "rust", "functions", "sdks"}
    for role, pin in bom["sources"].items():
        assert pin["git"].startswith("https://github.com/Nanofaas/"), role
        assert re.fullmatch("[0-9a-f]{40}", pin["rev"]), role
        assert pin["version"]
    assert all(re.fullmatch("sha256:[0-9a-f]{64}", digest) for digest in bom["images"])
    assert re.fullmatch(r"\d+\.\d+\.\d+", bom["pluginVersion"])
    assert "nanofaasPluginVersion=" + bom["pluginVersion"] in (ROOT / "gradle.properties").read_text().splitlines()


def test_helm_versions_match_java_pin():
    java_version = read("bom.yaml")["sources"]["java"]["version"]
    chart = read("deploy/helm/nanofaas/Chart.yaml")
    values = read("deploy/helm/nanofaas/values.yaml")

    assert chart["version"] == java_version
    assert chart["appVersion"] == java_version
    assert values["controlPlane"]["image"]["tag"] == ""

    for demo in values["demos"]["functions"]:
        repository, _, tag = demo["image"].rpartition(":")
        if repository.startswith("ghcr.io/miciav/nanofaas/"):
            assert tag == f"v{java_version}", demo["name"]


def test_all_platform_recipes_use_v3():
    for path in (ROOT / "recipes").rglob("*.yaml"):
        assert read(path)["schemaVersion"] == 3, path


def test_local_demos():
    java = read("recipes/local-demo.yaml")
    rust = read("recipes/local-demo-rust.yaml")
    for recipe, mode in ((java, "jvm"), (rust, "rust")):
        assert recipe["controlPlane"]["build"]["mode"] == mode
        assert {(item["name"], item["sdk"]) for item in recipe["functions"]} == {
            ("word-stats", "python"), ("word-stats", "java-lite")}
        assert len(recipe["functions"]) == 2
    assert java["controlPlane"]["modules"] == rust["controlPlane"]["modules"]


def test_core_pair():
    profiles = read("bom.yaml")["profiles"]
    for role, mode in (("java", "jvm"), ("rust", "rust")):
        recipe = read(profiles["core"][role])
        assert recipe["schemaVersion"] == 3
        assert recipe["controlPlane"]["modules"] == []
        assert recipe["controlPlane"]["build"]["mode"] == recipe["cli"]["build"]["mode"] == mode
        assert "functions" not in recipe and "services" not in recipe


def test_managed_pair_adds_only_the_provider_to_core():
    profiles = read("bom.yaml")["profiles"]
    for role in ("java", "rust"):
        expected = read(profiles["core"][role])
        expected["name"] = f"managed-{role}"
        expected["controlPlane"]["modules"] = ["container-deployment-provider"]
        assert read(profiles["managed"][role]) == expected


def test_cli_contract_recipes():
    functions = []
    for role, mode in (("java", "jvm"), ("rust", "rust")):
        recipe = read(f"recipes/cli-contract-{role}.yaml")
        assert recipe["schemaVersion"] == 3
        assert recipe["controlPlane"]["modules"] == ["runtime-config", "container-deployment-provider"]
        assert recipe["controlPlane"]["build"]["mode"] == recipe["cli"]["build"]["mode"] == mode
        assert "container" not in recipe["controlPlane"]
        worker, = recipe["functions"]
        assert (worker["name"], worker["sdk"]) == ("word-stats", "java")
        functions.append(worker)
    assert functions[0] == functions[1]


def test_standalone_cli_recipes_belong_to_the_control_planes():
    for profile in ("cli-core", "cli-admin", "cli-offload"):
        assert not (ROOT / "recipes" / f"{profile}.yaml").exists()


def test_admin_pair():
    profiles = read("bom.yaml")["profiles"]
    for role in ("java", "rust"):
        admin = read(profiles["admin"][role])
        core = read(profiles["core"][role])
        assert admin["name"] == f"admin-{role}"
        assert admin["controlPlane"]["modules"] == ["async-queue", "runtime-config", "sync-queue"]
        assert admin["controlPlane"]["build"] == core["controlPlane"]["build"]
        assert admin["cli"] == core["cli"]
        assert "functions" not in admin and "services" not in admin
