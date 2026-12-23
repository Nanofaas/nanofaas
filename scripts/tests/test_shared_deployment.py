"""Contracts for the shared opt-in stack and the former kubectl manifests."""
from pathlib import Path
import subprocess

import pytest
import yaml

DEPLOY = Path(__file__).resolve().parents[2] / "deploy"


def test_observability_bind_mounts_resolve_in_the_platform():
    stack = DEPLOY / "observability"
    compose = yaml.safe_load((stack / "compose.yaml").read_text())
    for service in compose["services"].values():
        for mount in service.get("volumes", []):
            source = mount.partition(":")[0]
            if source.startswith("./"):
                assert (stack / source).is_file()
    assert (stack / "fluent-bit-journal.conf").is_file()


@pytest.mark.parametrize("runtime", ["java", "rust"])
@pytest.mark.parametrize("inventory", [False, True])
def test_raw_manifest_contract(runtime, inventory):
    helm = DEPLOY / "helm"
    cp = {"runtime": runtime, "modules": ["k8s-deployment-provider"],
          "image": {"repository": f"example.invalid/{runtime}", "tag": "probe"}}
    output = subprocess.check_output(
        ["helm", "template", "nanofaas", str(helm / "nanofaas"), "-f", str(helm / "values-raw.yaml"), "-f", "-"],
        input=yaml.safe_dump({"controlPlane": cp, "rbac": {"nodeImageInventory": inventory}}), text=True)
    records = [d for d in yaml.safe_load_all(output) if d]
    kinds = {d["kind"]: d for d in records}
    expected = {"Namespace", "ServiceAccount", "Role", "RoleBinding", "Deployment", "Service"}
    if inventory:
        expected.update(("ClusterRole", "ClusterRoleBinding"))
        assert kinds["ClusterRole"]["rules"] == [{"apiGroups": [""], "resources": ["nodes"], "verbs": ["list"]}]
    assert set(kinds) == expected
    assert len(records) == len(expected)
    assert kinds["Namespace"]["metadata"]["name"] == "nanofaas"
    deployment = kinds["Deployment"]
    assert deployment["metadata"]["name"] == "nanofaas-control-plane"
    spec = deployment["spec"]
    assert spec["replicas"] == 1
    assert kinds["Service"]["metadata"]["name"] == "control-plane"
    assert kinds["Service"]["spec"]["selector"] == spec["selector"]["matchLabels"] == {"app": "nanofaas-control-plane"}
    pod = spec["template"]["spec"]
    assert pod["serviceAccountName"] == kinds["ServiceAccount"]["metadata"]["name"]
    assert kinds["RoleBinding"]["subjects"][0]["name"] == pod["serviceAccountName"]
    assert any("discovery.k8s.io" in r["apiGroups"] and "endpointslices" in r["resources"]
               and set(r["verbs"]) == {"get", "list", "watch"} for r in kinds["Role"]["rules"])
    server, = pod["containers"]
    assert server["resources"]["limits"] == {"cpu": "500m", "memory": "1Gi"}
    assert [port["containerPort"] for port in server["ports"]] == [8080, 8081]
    for probe in ("liveness", "readiness"):
        assert server[f"{probe}Probe"]["httpGet"]["path"] == f"/actuator/health/{probe}"
    env = {row["name"]: row.get("value") for row in server["env"]}
    if runtime == "java":
        assert server["args"] == [env["JAVA_TOOL_OPTIONS"]] == ["-Dreactor.netty.ioWorkerCount=1"]
    else:
        assert "JAVA_TOOL_OPTIONS" not in env
        assert server["args"] == ["--listen", "0.0.0.0:8080", "--management-listen", "0.0.0.0:8081"]
