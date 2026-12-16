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
        if not {"list", "missing", "replicas", "register", "invoke", "patchTimeout"} <= http.keys():
            failures.append(f"{role}: incomplete HTTP probes")
        if http.get("list") != [200, []] or http.get("register") != 201:
            failures.append(f"{role}: list or registration failed")
        if http.get("invoke") != [202, "true", "success", 202, "text/plain", "hello"]:
            failures.append(f"{role}: invalid marked text/plain response")
        schemas = report["openapi"].get("components", {}).get("schemas", {})
        update = schemas.get("FunctionUpdateRequest", {}).get("properties", {})
        maximum = update.get("timeoutMs", {}).get("maximum")
        status, value = http.get("patchTimeout", [None, None])
        if status == 200 and maximum is not None and value is not None and value > maximum:
            failures.append(f"{role}: PATCH accepted timeoutMs={value} above schema maximum {maximum}")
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
