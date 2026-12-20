"""Compare live probe reports. Schema and runtime findings are separate."""
import json
from pathlib import Path


def differences(left, right, path):
    if type(left) is not type(right):
        yield path
    elif isinstance(left, dict):
        for key in sorted(left.keys() | right.keys()):
            child = f"{path}/{key}"
            if key not in left or key not in right:
                yield child
            else:
                yield from differences(left[key], right[key], child)
    elif isinstance(left, list) and len(left) == len(right):
        for i, (a, b) in enumerate(zip(left, right)):
            yield from differences(a, b, f"{path}/{i}")
    elif left != right:
        yield path


def contract(node, parent=""):
    """Keep structural OpenAPI data, including fields actually named 'description'."""
    if isinstance(node, list):
        return [contract(value) for value in node]
    if not isinstance(node, dict):
        return node
    result = {}
    for key, value in node.items():
        key = str(key)
        if not parent and key in {"x-nanofaas-m1", "x-nanofaas-m2"}:
            continue
        if key in {"example", "examples"} and parent not in {"properties", "schemas", "components"}:
            continue
        if key in {"summary", "description"} and isinstance(value, str):
            continue
        if parent == "info" and key == "title":
            continue
        result[key] = contract(value, key)
    return result


def compare_profile(left: Path, right: Path) -> list[str]:
    java, rust = (json.loads(path.read_text()) for path in (left, right))
    failures = []
    for role, report in (("java", java), ("rust", rust)):
        if report["role"] != role or not report["openapi"].get("paths"):
            failures.append(f"{role}: wrong implementation or empty OpenAPI")
        http = report["http"]
        managed = any(module.endswith("-deployment-provider") for module in report["modules"])
        replicas = [404, "FUNCTION_NOT_FOUND" if managed else "NOT_FOUND"]
        expected = {
            "missing": [404, "FUNCTION_NOT_FOUND"],
            "replicas": replicas,
            "setReplicas": replicas,
            "patchAtLimit": [200, 300000],
            "patchTimeout": [400, "VALIDATION_ERROR"],
            "afterRejectedPatch": [200, 300000],
        }
        paths = report["openapi"].get("paths", {})
        if "runtime-config" in report["modules"]:
            expected["runtimeConfigStatus"] = 200
            if "get" not in paths.get("/v1/admin/runtime-config", {}):
                failures.append(f"{role}: runtime config GET missing from OpenAPI")
            if report.get("runtimeConfigCli") != 0:
                failures.append(f"{role}: control-plane config get failed")
            snapshot = http.get("runtimeConfig", {})
            namespaces = snapshot.get("namespaces")
            if (type(snapshot.get("revision")) is not int or not isinstance(namespaces, list)
                    or "control-plane" not in namespaces):
                failures.append(f"{role}: invalid runtime config snapshot")
            strategies = [strategy for module, strategy in (
                ("async-queue", "per-function"), ("sync-queue", "shared-queue"),
            ) if module in report["modules"]]
            if strategies or (isinstance(namespaces, list) and "scheduler" in namespaces):
                scheduler = snapshot.get("scheduler")
                available = scheduler.get("available") if isinstance(scheduler, dict) else None
                if (not isinstance(scheduler, dict) or not isinstance(available, list)
                        or not available or available != strategies
                        or scheduler.get("strategy") not in available
                        or scheduler.get("persistence") != "restart"):
                    failures.append(f"{role}: invalid runtime config scheduler")
            if "sync-queue" in report["modules"] and (
                    not isinstance(namespaces, list) or "sync-queue" not in namespaces):
                failures.append(f"{role}: missing runtime config sync-queue namespace")
        if "async-queue" in report["modules"]:
            expected["enqueue"] = [202, "queued", True]
            responses = paths.get("/v1/functions/{name}:enqueue", {}).get("post", {}).get("responses", {})
            if "202" not in responses or "501" in responses:
                failures.append(f"{role}: async queue responses missing from OpenAPI")
        if "sync-queue" in report["modules"]:
            responses = paths.get("/v1/functions/{name}:invoke", {}).get("post", {}).get("responses", {})
            if "X-Queue-Reject-Reason" not in responses.get("429", {}).get("headers", {}):
                failures.append(f"{role}: sync queue rejection header missing from OpenAPI")
        for key, value in expected.items():
            if http.get(key) != value:
                failures.append(f"{role}: unexpected {key} result {http.get(key)!r}")
        routes = paths.get("/v1/functions/{name}/replicas", {})
        if any((method in routes) != managed for method in ("get", "put")):
            failures.append(f"{role}: replica operations disagree with provider selection")
        if http.get("list") != [200, []] or http.get("register") != 201:
            failures.append(f"{role}: list or registration failed")
        if http.get("invoke") != [202, "true", "success", 202, "text/plain", "hello"]:
            failures.append(f"{role}: invalid marked text/plain response")
        schemas = report["openapi"].get("components", {}).get("schemas", {})
        update = schemas.get("FunctionUpdateRequest", {}).get("properties", {})
        maximum = update.get("timeoutMs", {}).get("maximum")
        if maximum != 300000:
            failures.append(f"{role}: unexpected timeoutMs maximum {maximum!r}")
        if report["cli"] != [0, "echo\tunused\n", ""]:
            failures.append(f"{role}: unexpected fn list result")
    for field in ("revision", "http", "cli"):
        failures.extend(differences(java[field], rust[field], field))
    if sorted(java["modules"]) != sorted(rust["modules"]):
        failures.append("modules")
    failures.extend(differences(contract(java["openapi"]), contract(rust["openapi"]), "openapi"))
    return failures


def verify_matrix(previous, current, results):
    failures = []
    if not current:
        failures.append("empty profile matrix")
    for name in sorted(previous.keys() - current.keys()):
        failures.append(f"{name}: removed profile")
    for name in sorted(current.keys() & previous.keys()):
        if current[name] != previous[name]:
            failures.append(f"{name}: replaced recipe pair")
    for name in sorted(current.keys() ^ results.keys()):
        failures.append(f"{name}: mismatch between declared and executed profiles")
    for name in sorted(results):
        failures.extend(f"{name}: {item}" for item in results[name])
    return failures
