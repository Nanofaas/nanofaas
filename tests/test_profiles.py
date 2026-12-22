import json
from pathlib import Path
import sys

import pytest
import yaml

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "scripts"))


def evidence(tmp_path, role, /, **changes):
    report = {
        "role": role, "modules": [], "revision": "a" * 40,
        "openapi": {"openapi": "3.0.3", "paths": {"/v1/functions": {"get": {}}}},
        "http": {"list": [200, []], "missing": [404, "FUNCTION_NOT_FOUND"],
                 "replicas": [404, "NOT_FOUND"], "register": 201,
                 "duplicate": [409, "FUNCTION_ALREADY_EXISTS"], "delete": 204,
                 "afterDelete": [404, "FUNCTION_NOT_FOUND"], "patchTimeout": [400, "VALIDATION_ERROR"],
                 "patchAtLimit": [200, 300000], "afterRejectedPatch": [200, 300000, "false"],
                 "patchExternalImage": [400, "BAD_REQUEST"], "patchExternalEnv": [400, "BAD_REQUEST"],
                 "setReplicas": [404, "NOT_FOUND"],
                 "invoke": [202, "true", "success", 202, "text/plain", "hello"]},
        "cli": [0, "echo\tunused\n", ""],
        **changes,
    }
    report["openapi"].setdefault("components", {}).setdefault("schemas", {}).setdefault(
        "FunctionUpdateRequest", {"properties": {"timeoutMs": {"maximum": 300000}}})
    file = tmp_path / f"{role}.json"
    file.write_text(json.dumps(report))
    return file


def test_drift(tmp_path):
    from compare_profile import compare_profile

    def trace(rust):
        types = {"type": "integer"} if rust else {}
        integer = {"type": "integer", **({"format": "int64"} if rust else {})}
        unit = {"enum": ["requests/s"], **({"type": "string"} if rust else {})}
        responses = {"200": {}, **({"404": {}} if rust else {})}
        return {
            "paths": {"/v1/admin/forecasting/trace": {verb: {"responses": responses}
                                                    for verb in ["get", "put"]}},
            "components": {"schemas": {
                "ForecastTrace": {"properties": {
                    "schemaVersion": {"enum": [1], **types}, "revision": integer,
                    "entries": {"items": {"properties": {"unit": unit, "generation": integer}}},
                }},
                "P2pConfigPatch": {"additionalProperties": False} if rust else {},
            }},
        }
    diffs = compare_profile(evidence(tmp_path, "java", openapi=trace(False)),
                            evidence(tmp_path, "rust", openapi=trace(True)))
    assert len(diffs) == 7
    for path in ("schemaVersion/type", "revision/format", "generation/format", "unit/type",
                 "get/responses/404", "put/responses/404",
                 "P2pConfigPatch/additionalProperties"):
        assert any(path in d for d in diffs)


def test_example():
    from compare_profile import contract
    schema = {"type": "string", "example": "sample"}
    assert contract(schema) == {"type": "string"}
    assert contract({"properties": {"example": schema}}) == {"properties": {"example": {"type": "string"}}}


def test_matrix():
    from compare_profile import verify_matrix
    pair = {"java": "core-java", "rust": "core-rust"}
    current = {"core": pair}
    assert not verify_matrix(current, current, {"core": []})
    assert verify_matrix(current, {}, {})
    assert verify_matrix(current, current, {})
    assert verify_matrix(current, {"core": {"java": "other", "rust": "core-rust"}}, {"core": []})
    assert verify_matrix(current, current, {"core": ["drift"]})
    assert verify_matrix(current, current, {"core": [], "extra": []})


def test_protocol(tmp_path):
    from compare_profile import compare_profile
    java = evidence(tmp_path, "java")
    rust = evidence(tmp_path, "rust")
    assert compare_profile(java, rust) == []
    for field, value in (("role", "java"), ("revision", "b" * 40), ("modules", ["a"]),
                         ("cli", [1, "", ""]), ("http", {}), ("openapi", {})):
        assert compare_profile(java, evidence(tmp_path, "rust", **{field: value}))
    for role in ("java", "rust"):
        path = evidence(tmp_path, role)
        report = json.loads(path.read_text())
        report["http"]["invoke"][-1] = "wrong"
        path.write_text(json.dumps(report))
    assert compare_profile(java, rust)


@pytest.mark.parametrize(("key", "invalid"), [
    ("duplicate", [201, None]),
    ("delete", 202),
    ("afterDelete", [200, None]),
    ("patchAtLimit", [400, "VALIDATION_ERROR"]),
    ("patchTimeout", [200, 300001]),
    ("afterRejectedPatch", [200, 300000, None]),
    ("patchExternalImage", [200, None]),
    ("patchExternalEnv", [200, None]),
    ("replicas", [404, "FUNCTION_NOT_FOUND"]),
    ("setReplicas", [405, "METHOD_NOT_ALLOWED"]),
])
def test_shared_regression_is_not_parity(tmp_path, key, invalid):
    from compare_profile import compare_profile
    paths = [evidence(tmp_path, role) for role in ("java", "rust")]
    for path in paths:
        report = json.loads(path.read_text())
        report["http"][key] = invalid
        path.write_text(json.dumps(report))
    assert compare_profile(*paths)


def test_managed_replica_contract_requires_both_routes_and_lookup_errors(tmp_path):
    from compare_profile import compare_profile

    paths = [evidence(tmp_path, role) for role in ("java", "rust")]
    reports = [json.loads(path.read_text()) for path in paths]
    route = "/v1/functions/{name}/replicas"
    for path, report in zip(paths, reports):
        report["modules"] = ["container-deployment-provider"]
        report["openapi"]["paths"][route] = {"get": {}, "put": {}}
        report["http"]["replicas"] = report["http"]["setReplicas"] = [404, "FUNCTION_NOT_FOUND"]
        path.write_text(json.dumps(report))
    assert compare_profile(*paths) == []
    for path, report in zip(paths, reports):
        del report["openapi"]["paths"][route]["put"]
        path.write_text(json.dumps(report))
    assert any("replica operations" in item for item in compare_profile(*paths))


def test_missing_timeout_bound_is_a_failure_even_if_both_servers_agree(tmp_path):
    from compare_profile import compare_profile

    paths = [evidence(tmp_path, role) for role in ("java", "rust")]
    for path in paths:
        report = json.loads(path.read_text())
        del report["openapi"]["components"]["schemas"]["FunctionUpdateRequest"]["properties"]["timeoutMs"]["maximum"]
        path.write_text(json.dumps(report))
    assert any("timeoutMs" in item for item in compare_profile(*paths))


def test_stale_report(tmp_path):
    from run_profiles import verify_distribution
    recipe = tmp_path / "core-java.yaml"
    recipe.write_bytes(b"recipe")
    out = tmp_path / "build/recipes/core-java"
    out.mkdir(parents=True)
    (out / "distribution.json").write_text(json.dumps({
        "source": {"revision": "a" * 40, "dirty": False},
    }))
    with pytest.raises(ValueError, match="stale distribution"):
        verify_distribution(tmp_path, recipe, "java", {}, "b" * 40)


def test_deploy():
    compose = ROOT / "deploy/compose"
    for filename in ["compose.yaml", "offload-loadtest.yaml"]:
        services = yaml.safe_load((compose / filename).read_text())["services"]
        for service in services.values():
            assert "build" not in service
            for volume in service.get("volumes", []):
                if volume.startswith("."):
                    assert (compose / volume.split(":")[0]).is_file()
    assert (ROOT / "deploy/helm/nanofaas/Chart.yaml").is_file()
    assert "sdk-java" in (ROOT / "integration/java/build.gradle").read_text()


def test_compose_deployment():
    root = ROOT / "deploy/compose"
    compose = yaml.safe_load((root / "compose.yaml").read_text())
    services = compose["services"]
    assert "registry" not in services
    control = services["control-plane"]
    assert control["image"] == "${NANOFAAS_CONTROL_PLANE_IMAGE:-nanofaas/local-demo/control-plane:local}"
    assert control["user"] == "0:0"
    assert "/var/run/docker.sock:/var/run/docker.sock" in control["volumes"]
    assert control["networks"] == ["nanofaas"]
    assert compose["networks"]["nanofaas"]["name"] == "nanofaas"
    env = control["environment"]
    assert not any("CALLBACK_URL" in key for key in env)
    assert env["NANOFAAS_METRICS_PROFILE"] == "advanced"
    assert env["NANOFAAS_REGISTRY_PATH"] == "/var/lib/nanofaas/functions.json"
    assert "control-plane-data:/var/lib/nanofaas" in control["volumes"]
    assert "control-plane-data" in compose["volumes"]

    prometheus = services["prometheus"]
    assert prometheus["image"] == "prom/prometheus:v3.9.1"
    assert "./prometheus.yml:/etc/prometheus/prometheus.yml:ro" in prometheus["volumes"]
    assert "nanofaas" in prometheus["networks"]
    jobs = yaml.safe_load((root / "prometheus.yml").read_text())["scrape_configs"]
    job = next(job for job in jobs if job["job_name"] == "nanofaas-control-plane")
    assert job["metrics_path"] == "/actuator/prometheus"
    assert any("control-plane:8081" in cfg["targets"] and cfg["labels"]["app"] == "nanofaas-control-plane"
               for cfg in job["static_configs"])


@pytest.mark.parametrize("role", ["java", "rust"])
def test_smoke_uses_shared_compose_defaults(role):
    from smoke_compose import smoke_config
    compose = yaml.safe_load((ROOT / "deploy/compose/compose.yaml").read_text())
    env = compose["services"]["control-plane"]["environment"]
    defaults = {k: v for k, v in env.items() if v is not None}
    assert defaults["NANOFAAS_CONTAINERLOCAL_RUNTIMEADAPTER"] == "docker-java"
    assert defaults["NANOFAAS_CONTAINERLOCAL_NETWORKNAME"] == compose["networks"]["nanofaas"]["name"]
    for key in ("NANOFAAS_P2P_SHAREFUNCTIONS", "NANOFAAS_P2P_SHAREIMAGES",
                "NANOFAAS_P2P_SHARERESOURCES", "NANOFAAS_CONCURRENCYCONTROL_TOTALBUDGET",
                "NANOFAAS_SCHEDULER_STRATEGY"):
        assert env[key] is None
    assert not any(key.startswith("NANOFAAS_DEPLOYMENT_DEFAULT") for key in env)
    config = smoke_config(role, {role: "server", "java-lite": "worker"}, "checker")
    expected = {**defaults, "NANOFAAS_REGISTRY_PATH": "/tmp/functions.json"}
    if role == "rust":
        expected["DOCKER_HOST"] = "unix:///fixture/engine.sock"
    assert config["services"]["control-plane"]["environment"] == expected


def test_compose_smoke():
    from smoke_compose import smoke_config
    config = smoke_config("java", {"java": "server", "java-lite": "worker"}, "checker")
    services = config["services"]
    assert services["control-plane"]["image"] == "server"
    assert services["worker"]["image"] == "worker"
    assert config["networks"]["default"]["internal"] is True
    assert all(not {"ports", "volumes", "build", "privileged"} & service.keys()
               for service in services.values())


def test_rust_smoke():
    from smoke_compose import smoke_config
    config = smoke_config("rust", {"rust": "server", "java-lite": "worker"}, "checker")
    server = config["services"]["control-plane"]
    assert server["environment"]["NANOFAAS_CONTAINERLOCAL_RUNTIMEADAPTER"] == "docker-java"
    assert server["environment"]["DOCKER_HOST"] == "unix:///fixture/engine.sock"
    assert server["volumes"] == ["fixture:/fixture:ro"]
    assert "docker.sock" not in json.dumps(config)


@pytest.mark.parametrize(("regression", "message"), [
    ("disabled", "runtimeConfigStatus"),
    ("async", "async queue"),
    ("sync", "sync queue"),
    ("enqueue", "enqueue"),
    ("missingStrategy", "scheduler"),
    ("emptyStrategies", "scheduler"),
    ("wrongStrategy", "scheduler"),
    ("missingPersistence", "scheduler"),
    ("missingSyncNamespace", "sync-queue namespace"),
    ("replicas", "replica operations"),
    ("cli", "config get"),
])
def test_shared_admin_regressions(tmp_path, regression, message):
    from compare_profile import compare_profile

    paths = [evidence(tmp_path, role) for role in ("java", "rust")]
    for path in paths:
        report = json.loads(path.read_text())
        report["modules"] = ["async-queue", "runtime-config", "sync-queue"]
        routes = report["openapi"]["paths"]
        routes["/v1/admin/runtime-config"] = {"get": {}}
        routes["/v1/functions/{name}:enqueue"] = {"post": {"responses": {"202": {}}}}
        routes["/v1/functions/{name}:invoke"] = {"post": {"responses": {
            "429": {"headers": {"X-Queue-Reject-Reason": {}}}
        }}}
        report["http"].update(enqueue=[202, "queued", True], runtimeConfigStatus=200, runtimeConfig={
            "revision": 0, "namespaces": ["control-plane", "scheduler", "sync-queue"],
            "scheduler": {"strategy": "per-function", "available": ["per-function", "shared-queue"],
                          "persistence": "restart"},
        })
        report["runtimeConfigCli"] = 0
        path.write_text(json.dumps(report))
    assert compare_profile(*paths) == []

    for path in paths:
        report = json.loads(path.read_text())
        routes = report["openapi"]["paths"]
        if regression == "disabled":
            report["http"]["runtimeConfigStatus"] = 404
        elif regression == "async":
            routes["/v1/functions/{name}:enqueue"]["post"]["responses"] = {"501": {}}
        elif regression == "sync":
            routes["/v1/functions/{name}:invoke"]["post"]["responses"]["429"] = {}
        elif regression == "enqueue":
            report["http"]["enqueue"] = [501, None, False]
        elif regression == "missingStrategy":
            del report["http"]["runtimeConfig"]["scheduler"]["strategy"]
        elif regression == "emptyStrategies":
            report["http"]["runtimeConfig"]["scheduler"]["available"] = []
        elif regression == "wrongStrategy":
            report["http"]["runtimeConfig"]["scheduler"]["strategy"] = "other"
        elif regression == "missingPersistence":
            del report["http"]["runtimeConfig"]["scheduler"]["persistence"]
        elif regression == "missingSyncNamespace":
            report["http"]["runtimeConfig"]["namespaces"].remove("sync-queue")
        elif regression == "replicas":
            routes["/v1/functions/{name}/replicas"] = {"get": {}, "put": {}}
        elif regression == "cli":
            report["runtimeConfigCli"] = 1
        path.write_text(json.dumps(report))
    assert any(message in item for item in compare_profile(*paths))


def test_profile_worker_checks_the_full_baseline_and_exact_results():
    from compare_profile import verify_matrix

    current = {"core": {"java": "a", "rust": "b"}, "admin": {"java": "c", "rust": "d"}}
    results = {"core": []}
    assert not verify_matrix(current, current, results, profile="core")
    assert verify_matrix(current, current, {}, profile="core")
    assert verify_matrix(current, current, {"other": []}, profile="other")
    assert verify_matrix(current, {"core": current["core"]}, results, profile="core")
    assert verify_matrix(current, dict(current, admin={}), results, profile="core")
    assert verify_matrix(current, current, {"core": ["bad status"]}, profile="core")
