from pathlib import Path

import yaml

ROOT = Path(__file__).resolve().parents[2]
COMPOSE = ROOT / "deploy" / "compose" / "offload-loadtest.yaml"


def test_offload_recipe_builds_the_compose_image():
    recipe = yaml.safe_load((ROOT / "recipes/offload-loadtest.yaml").read_text())
    services = yaml.safe_load(COMPOSE.read_text())["services"]
    plane = recipe["controlPlane"]
    assert set(plane["modules"]) == {"container-deployment-provider", "offload", "sync-queue"}
    assert plane["build"]["mode"] == "jvm"
    image = f'{recipe["registry"]["repository"]}/{plane["container"]["image"]}:{recipe["registry"]["tag"]}'
    assert {service["image"] for service in services.values()} == {image}


def test_offload_loadtest_compose_has_isolated_edge_and_cloud_control_planes():
    compose = COMPOSE.read_text(encoding="utf-8")

    assert "edge-control-plane:" in compose
    assert "cloud-control-plane:" in compose
    assert '"8080:8080"' in compose
    assert '"8081:8081"' in compose
    assert '"19090:8080"' in compose
    assert '"19091:8081"' in compose
    assert "edge-control-plane-data:/var/lib/nanofaas" in compose
    assert "cloud-control-plane-data:/var/lib/nanofaas" in compose
    assert "NANOFAAS_OFFLOAD_TARGETURL: http://cloud-control-plane:8080" in compose
    assert "CALLBACK_URL" not in compose
    assert "NANOFAAS_CONTAINERLOCAL_NETWORKNAME: nanofaas-offload-loadtest" in compose
    assert "NANOFAAS_CONTAINERLOCAL_RUNTIMEADAPTER: docker-java" in compose
    assert "NANOFAAS_DEPLOYMENT_DEFAULT" not in compose
    assert "/var/run/docker.sock:/var/run/docker.sock" in compose
