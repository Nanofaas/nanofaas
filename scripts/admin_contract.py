"""Exercise the forecasting and P2P admin routes of a selected distribution."""

TRACE = "/v1/admin/forecasting/trace"
CONFIG = "/v1/admin/p2p/config"
MODULES = {"forecasting", "p2p-discovery"}


def check_document(document, modules):
    paths = document["paths"]
    schemas = document["components"]["schemas"]
    for module, path, methods, schema in (
        ("forecasting", TRACE, ("get", "put"), "ForecastTrace"),
        ("p2p-discovery", CONFIG, ("get", "patch"), "P2pConfigPatch"),
    ):
        if module not in modules:
            if path in paths or schema in schemas:
                raise ValueError(f"{module}: excluded API in OpenAPI")
            continue
        if schema not in schemas or not all(method in paths.get(path, {}) for method in methods):
            raise ValueError(f"{module}: missing OpenAPI operations or schema")

    if "forecasting" in modules:
        trace = schemas["ForecastTrace"]["properties"]
        entry = trace["entries"]["items"]["properties"]
        for field in (trace["revision"], entry["generation"]):
            if field.get("type") != "integer" or field.get("format") != "int64":
                raise ValueError("ForecastTrace: expected signed 64-bit revision and generation")
        if trace["schemaVersion"].get("type") != "integer" or entry["unit"].get("type") != "string":
            raise ValueError("ForecastTrace: missing enum types")
        if any("404" not in paths[TRACE][method]["responses"] for method in ("get", "put")):
            raise ValueError("ForecastTrace: missing disabled response")
    if "p2p-discovery" in modules and schemas["P2pConfigPatch"].get("additionalProperties") is not False:
        raise ValueError("P2pConfigPatch: unknown settings must be rejected")


def probe_admin(send, modules, enabled):
    results = {}

    def expect(name, path, status, data=None, method="GET", headers=None):
        code, body, _ = send(path, data, method=method, headers=headers)
        if code != status:
            raise ValueError(f"{method} {path}: expected {status}, got {code} {body!r}")
        results[name] = [code, body]
        return body

    # Exercise values that cannot be represented by signed 32-bit integers.
    trace = {
        "schemaVersion": 1, "revision": 4294967297, "nodeId": "edge", "provider": "oracle",
        "producedAt": "2026-01-01T00:00:00Z",
        "entries": [{"function": "echo", "generation": 4294967298, "rate": 1, "unit": "requests/s",
                     "start": "2026-01-01T00:00:00Z", "end": "2026-01-01T00:01:00Z"}],
    }
    active = enabled and "forecasting" in modules
    status = 200 if active else 404
    initial = expect("get", TRACE, status)
    installed = expect("put", TRACE, status, trace, "PUT", {"If-Match": "0"})
    if active:
        expected = {"revision": trace["revision"], "entryCount": 1, "nodeId": trace["nodeId"],
                    "producedAt": trace["producedAt"]}
        if initial["revision"] != 0 or installed != expected or expect("read", TRACE, 200) != expected:
            raise ValueError("Forecast trace was not installed exactly once")

    invalid = {"shareImages": True, "unknownKey": 1}
    if not enabled or "p2p-discovery" not in modules:
        body = expect("patch", CONFIG, 404, invalid, "PATCH")
        if "p2p-discovery" in modules and body is not None:
            raise ValueError("Disabled P2P PATCH must return an empty 404")
        return results

    before = expect("before", CONFIG, 200)
    rejection = expect("patch", CONFIG, 400, invalid, "PATCH")
    after = expect("after", CONFIG, 200)
    if rejection != {"error": "unknown setting: unknownKey"}:
        raise ValueError(f"Unexpected P2P rejection: {rejection!r}")
    if before["effective"]["shareImages"] is not False or before != after:
        raise ValueError("Rejected PATCH changed P2P state")
    applied = expect("valid", CONFIG, 200, {"shareImages": True}, "PATCH")
    if applied["effective"]["shareImages"] is not True:
        raise ValueError("Valid P2P update was ignored")
    return results
