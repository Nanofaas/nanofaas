from __future__ import annotations

import hashlib
import json
import os
import subprocess
import sys
from pathlib import Path

import pytest
import yaml


ROOT = Path(__file__).resolve().parents[2]
CHART = ROOT / "deploy/helm/nanofaas"
BINARY = "nanofaas-control-plane"
MANIFEST = "artifact-manifest.json"
QUEUES = ["async-queue", "sync-queue"]
PORTS = [(8080, 8081, 1048576), (18080, 18081, 64)]
CAPACITY = {
    "INGRESSBODYBYTES": 1048576,
    "EXECUTIONSGLOBAL": 4096,
    "EXECUTIONSPERFUNCTION": 512,
    "CANONICALINPUTBYTESGLOBAL": 134217728,
    "CANONICALINPUTBYTESPERFUNCTION": 33554432,
    "WAITERSGLOBAL": 8192,
    "WAITERSPERFUNCTION": 1024,
    "MAXINPUTREFERENCES": 64,
    "RETAINEDINPUTMAXDEPTH": 32,
    "RETAINEDINPUTMAXCONTAINERENTRIES": 16384,
    "RETAINEDINPUTMAXVISITEDNODES": 65536,
    "RETAINEDINPUTMAXBYTESPEREXECUTION": 1048576,
}


def helm(tmp_path, values, *args):
    path = tmp_path / "values.json"
    path.write_text(json.dumps({"controlPlane": values}), encoding="utf-8")
    return subprocess.run(
        ["helm", "template", "nanofaas", str(CHART), "-f", str(path), *args],
        capture_output=True, text=True, timeout=15,
    )


def render_deployment(tmp_path, values, *args):
    result = helm(tmp_path, values, "--show-only", "templates/control-plane-deployment.yaml", *args)
    assert result.returncode == 0, result.stderr
    return yaml.safe_load(result.stdout)


def test_default_java_image_tracks_chart_app_version(tmp_path):
    chart = yaml.safe_load((CHART / "Chart.yaml").read_text(encoding="utf-8"))
    deployment = render_deployment(tmp_path, {})
    image = deployment["spec"]["template"]["spec"]["containers"][0]["image"]
    assert image == f"ghcr.io/miciav/nanofaas/control-plane:v{chart['appVersion']}"


def rust_values(modules):
    return {"runtime": "rust", "image": {"repository": "test/control-plane-rust", "tag": "test"},
            "modules": modules}


def artifact_fixture(tmp_path, modules, sources=None):
    data = b"test fixture for hash verification"
    (tmp_path / BINARY).write_bytes(data)
    if sources is None:
        sources = [module_source(module, "official") for module in modules]
    return {
        "schemaVersion": 1,
        "sourceCommit": "a" * 40,
        "binarySha256": hashlib.sha256(data).hexdigest(),
        "requestedModules": modules.copy(),
        "effectiveModules": modules.copy(),
        "moduleSources": sources,
    }


def module_source(module, origin):
    return {"id": module, "origin": origin, "version": "0.1.0", "revision": "a" * 40}


def write_manifest(tmp_path, manifest):
    (tmp_path / MANIFEST).write_text(json.dumps(manifest), encoding="utf-8")


def generate_values(artifact, *args):
    return subprocess.run(
        [sys.executable, str(ROOT / "scripts/rust-helm-values.py"), str(artifact),
         "--repository", "test/control-plane-rust", "--tag", "test", *args],
        capture_output=True, text=True, timeout=15,
    )


def override_settings(http, management, ingress, strategy):
    if http == 8080:
        return ()
    return (
        "--set", f"controlPlane.service.ports.http={http}",
        "--set", f"controlPlane.service.ports.actuator={management}",
        "--set", f"controlPlane.invocationCapacity.ingressBodyBytes={ingress}",
        "--set", f"controlPlane.scheduler.strategy={strategy}",
    )


def deployment_inputs(deployment):
    container = deployment["spec"]["template"]["spec"]["containers"][0]
    env = {}
    for entry in container["env"]:
        if "valueFrom" in entry:
            assert entry["valueFrom"] == {"fieldRef": {"fieldPath": "metadata.namespace"}}
            env[entry["name"]] = deployment["metadata"]["namespace"]
        else:
            env[entry["name"]] = entry["value"]
    return container["args"], env


def check_rendered_inputs(deployment, http, management, ingress, has_queue, strategy):
    pod = deployment["spec"]["template"]["spec"]
    container = pod["containers"][0]
    args, env = deployment_inputs(deployment)
    assert container["image"] == "test/control-plane-rust:test"
    assert "JAVA_TOOL_OPTIONS" not in env and not any(arg.startswith("-D") for arg in args)
    assert {"SERVER_PORT", "MANAGEMENT_SERVER_PORT"}.isdisjoint(env)
    assert args == ["--listen", f"0.0.0.0:{http}", "--management-listen", f"0.0.0.0:{management}"]
    assert not any(name.startswith("NANOFAAS_P2P_") for name in env)
    assert ("NANOFAAS_SCHEDULER_STRATEGY" in env) == has_queue
    if has_queue:
        assert env["NANOFAAS_SCHEDULER_STRATEGY"] == strategy
    assert env["NANOFAAS_REGISTRY_PATH"] == "/var/lib/nanofaas/functions.json"
    actual = {name.removeprefix("NANOFAAS_INVOCATIONCAPACITY_"): value for name, value in env.items()
              if name.startswith("NANOFAAS_INVOCATIONCAPACITY_")}
    expected = CAPACITY | {"INGRESSBODYBYTES": ingress}
    assert actual == {name: str(value) for name, value in expected.items()}
    assert not any(name.startswith("NANOFAAS_INVOCATION_CAPACITY_") for name in env)
    assert container["ports"] == [{"containerPort": http}, {"containerPort": management}]
    for probe in ("readiness", "liveness"):
        assert container[f"{probe}Probe"]["httpGet"] == {
            "path": f"/actuator/health/{probe}", "port": management,
        }
    assert pod["securityContext"] == {"runAsUser": 65532, "runAsGroup": 65532, "fsGroup": 65532}
    assert pod["volumes"][0]["persistentVolumeClaim"]["claimName"] == "nanofaas-control-plane-data"
    assert deployment["spec"]["replicas"] == 1
    assert deployment["spec"]["strategy"] == {"type": "Recreate"}


@pytest.mark.parametrize("modules", [[], QUEUES], ids=["core", "queues"])
@pytest.mark.parametrize("http,management,ingress", PORTS)
def test_rust_chart_inputs(tmp_path, modules, http, management, ingress):
    strategy = "shared-queue" if modules and http == 18080 else ""
    values = rust_values(modules)
    args = override_settings(http, management, ingress, strategy)
    deployment = render_deployment(tmp_path, values, *args)
    check_rendered_inputs(deployment, http, management, ingress, bool(modules), strategy)
    service = helm(tmp_path, values, "--show-only", "templates/control-plane-service.yaml", *args)
    assert service.returncode == 0, service.stderr
    assert [(port["port"], port["targetPort"]) for port in yaml.safe_load(service.stdout)["spec"]["ports"]] == [
        (http, http), (management, management),
    ]


@pytest.mark.parametrize("runtime", ["java", "rust"])
def test_scheduler_by_modules(tmp_path, runtime):
    cp = rust_values(["async-queue", "k8s-deployment-provider"]) | {"runtime": runtime}
    assert helm(tmp_path, cp | {"scheduler": {"strategy": "per-function"}}).returncode == 0
    shared = cp | {"scheduler": {"strategy": "shared-queue"}}
    bad = helm(tmp_path, shared)
    assert bad.returncode != 0 and "shared-queue" in bad.stderr
    assert helm(tmp_path, shared | {"modules": ["sync-queue"]}).returncode == 0


def test_java_without_modules_keeps_legacy_inputs(tmp_path):
    deployment = render_deployment(tmp_path, {"scheduler": {"strategy": "custom"}})
    args, env = deployment_inputs(deployment)
    assert env["NANOFAAS_SCHEDULER_STRATEGY"] == "custom"
    assert env["NANOFAAS_P2P_SHAREFUNCTIONS"] == "false"
    assert args == [env["JAVA_TOOL_OPTIONS"]] == ["-Dreactor.netty.ioWorkerCount=1"]


@pytest.mark.parametrize("runtime", ["java", "rust"])
def test_external_capabilities_require_selected_identity(tmp_path, runtime):
    identity = "async-queue@vendor"
    cp = rust_values([identity]) | {"runtime": runtime}
    assert helm(tmp_path, cp).returncode != 0
    cp["moduleCapabilities"] = {identity: {"p2pDiscovery": True}}
    args, env = deployment_inputs(render_deployment(tmp_path, cp))
    assert "NANOFAAS_P2P_SHAREFUNCTIONS" in env
    assert "NANOFAAS_SCHEDULER_STRATEGY" not in env
    assert helm(tmp_path, cp | {"modules": []}).returncode != 0
    assert helm(tmp_path, cp | {"scheduler": {"strategy": "per-function"}}).returncode != 0


@pytest.mark.parametrize("environment", ["NANOFAAS_SCHEDULER_STRATEGY", "NANOFAAS_P2P_SHAREFUNCTIONS"])
def test_java_extra_env_cannot_bypass_selected_modules(tmp_path, environment):
    cp = {"modules": [], "extraEnv": [{"name": environment, "value": "anything"}]}
    bad = helm(tmp_path, cp)
    assert bad.returncode != 0 and environment in bad.stderr


@pytest.mark.parametrize("modules,strategy", [([], "per-function"), (["async-queue"], "shared-queue"),
                                               (["sync-queue"], "per-function"), (QUEUES, "unknown")])
def test_rust_rejects_strategy_absent_from_distribution(tmp_path, modules, strategy):
    result = helm(tmp_path, rust_values(modules) | {"scheduler": {"strategy": strategy}})
    assert result.returncode != 0
    assert "controlPlane.scheduler.strategy" in result.stderr


@pytest.mark.parametrize("environment", ["JAVA_TOOL_OPTIONS", "NANOFAAS_SCHEDULER_STRATEGY",
                                          "NANOFAAS_P2P_SHAREFUNCTIONS"])
def test_rust_extra_env_cannot_bypass_runtime_inputs(tmp_path, environment):
    values = rust_values([]) | {"extraEnv": [{"name": environment, "value": ""}]}
    result = helm(tmp_path, values)
    assert result.returncode != 0
    assert environment in result.stderr


@pytest.mark.parametrize("image", [{}, {"repository": "test/rust"}, {"tag": "t"}])
def test_rust_requires_explicit_image(tmp_path, image):
    result = helm(tmp_path, {"runtime": "rust", "image": image, "modules": []})
    assert result.returncode != 0
    assert "controlPlane.image" in result.stderr


def test_rust_requires_explicit_module_selection(tmp_path):
    values = rust_values([])
    del values["modules"]
    result = helm(tmp_path, values)
    assert result.returncode != 0
    assert "controlPlane.modules" in result.stderr


@pytest.mark.parametrize("runtime", ["java", "rust"])
def test_rust_p2p_inputs_require_matching_module(tmp_path, runtime):
    p2p = {"runtime": runtime, "p2p": {"shareFunctions": True, "shareImages": True, "shareResources": True}}
    for modules in ([], ["p2p-discovery"]):
        pod = render_deployment(tmp_path, rust_values(modules) | p2p)["spec"]["template"]["spec"]
        env = {entry["name"]: entry.get("value") for entry in pod["containers"][0]["env"]}
        p2p_env = {name: value for name, value in env.items() if name.startswith("NANOFAAS_P2P_")}
        expected = {f"NANOFAAS_P2P_SHARE{name}": "true" for name in ("FUNCTIONS", "IMAGES", "RESOURCES")}
        assert p2p_env == (expected if modules else {})


@pytest.mark.parametrize("modules", [[], QUEUES], ids=["core", "queues"])
def test_generate_values_from_verified_fixture(tmp_path, modules):
    write_manifest(tmp_path, artifact_fixture(tmp_path, modules))
    result = generate_values(tmp_path)
    assert result.returncode == 0, result.stderr
    assert json.loads(result.stdout)["controlPlane"] == rust_values(modules)


@pytest.mark.parametrize("mutate,issue", [
    (lambda manifest: manifest.update(binarySha256="0" * 64), "binarySha256"),
    (lambda manifest: manifest.update(effectiveModules=[]), "effectiveModules"),
    (lambda manifest: manifest.update(requestedModules=QUEUES * 2), "requestedModules"),
    (lambda manifest: manifest.update(moduleSources=[]), "moduleSources"),
    (lambda manifest: manifest["moduleSources"][0].update(origin=""), "origin"),
    (lambda manifest: manifest["moduleSources"][0].update(origin="/different/source"), "moduleSources"),
])
def test_generate_values_rejects_inconsistent_artifact(tmp_path, mutate, issue):
    manifest = artifact_fixture(tmp_path, QUEUES)
    mutate(manifest)
    write_manifest(tmp_path, manifest)
    result = generate_values(tmp_path)
    assert result.returncode != 0 and not result.stdout
    assert issue in result.stderr


def test_external_capabilities_are_keyed_by_full_identity(tmp_path):
    origin = "/local work/my-queue@revision"
    identity = f"async-queue@{origin}"
    manifest = artifact_fixture(tmp_path, [identity], [module_source("async-queue", origin)])
    write_manifest(tmp_path, manifest)
    denied = generate_values(tmp_path)
    assert denied.returncode != 0 and not denied.stdout
    assert "--module-capabilities" in denied.stderr

    capabilities = {identity: {"schedulerStrategies": ["external-fifo"]}}
    path = tmp_path / "capabilities.json"
    path.write_text(json.dumps(capabilities), encoding="utf-8")
    generated = generate_values(tmp_path, "--module-capabilities", str(path))
    assert generated.returncode == 0, generated.stderr
    values = json.loads(generated.stdout)["controlPlane"]
    assert values["modules"] == [identity]
    assert values["moduleCapabilities"] == capabilities
    deployment = render_deployment(tmp_path, values | {"scheduler": {"strategy": "external-fifo"}})
    check_rendered_inputs(deployment, *PORTS[0], True, "external-fifo")
    rejected = helm(tmp_path, values | {"scheduler": {"strategy": "per-function"}})
    assert rejected.returncode != 0
    assert "controlPlane.scheduler.strategy" in rejected.stderr


@pytest.fixture(scope="module")
def rust_artifacts():
    directories = {key: os.environ.get(key) for key in ("RUST_CORE_DIR", "RUST_QUEUES_DIR")}
    if not any(directories.values()) and os.environ.get("NANOFAAS_REQUIRE_RUST_HELM_ARTIFACTS") != "1":
        pytest.skip("set RUST_CORE_DIR and RUST_QUEUES_DIR to run --dump-config against Rust binaries")
    for key, path in directories.items():
        assert path, f"{key} is required for verification with real Rust binaries"
        artifact = Path(path).resolve()
        assert (artifact / MANIFEST).is_file(), f"{key} lacks {MANIFEST}: {artifact}"
        assert os.access(artifact / BINARY, os.X_OK), f"{key} lacks executable {BINARY}: {artifact}"
        directories[key] = artifact
    return directories


@pytest.mark.parametrize("key,modules", [("RUST_CORE_DIR", []), ("RUST_QUEUES_DIR", QUEUES)])
@pytest.mark.parametrize("http,management,ingress", PORTS)
def test_rust_rendered_config(tmp_path, rust_artifacts, key, modules, http, management, ingress):
    artifact = rust_artifacts[key]
    generated = generate_values(artifact)
    assert generated.returncode == 0, generated.stderr
    values = json.loads(generated.stdout)["controlPlane"]
    assert values["modules"] == modules
    strategy = "shared-queue" if modules and http == 18080 else ""
    args = override_settings(http, management, ingress, strategy)
    deployment = render_deployment(tmp_path, values, *args)
    launch_args, environment = deployment_inputs(deployment)
    output = subprocess.run([artifact / BINARY, *launch_args, "--dump-config"], env=environment,
                            capture_output=True, text=True, timeout=15)
    assert output.returncode == 0, output.stderr
    config = json.loads(output.stdout)
    assert config["api_listen"] == f"0.0.0.0:{http}"
    assert config["management_listen"] == f"0.0.0.0:{management}"
    assert config["ingress_body_bytes"] == ingress
    assert config["catalog_path"] == "/var/lib/nanofaas/functions.json"
    if modules:
        assert config["initial_strategy"] == (strategy or "per-function")
    check_rendered_inputs(deployment, http, management, ingress, bool(modules), strategy)
