#!/usr/bin/env python3
"""Probe source OpenAPI operations through the packaged recipe CLIs."""

from __future__ import annotations

import argparse
import copy
import hashlib
import json
import shlex
import subprocess
import tempfile
import threading
import zipfile
from dataclasses import dataclass
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any
from urllib.parse import urlsplit

import yaml

ROOT = Path(__file__).resolve().parents[1]
METHODS = {"get", "post", "put", "patch", "delete", "head", "options", "trace"}
MODULES = {
    "cli-core": set(),
    "cli-admin": {"async-queue", "sync-queue", "runtime-config"},
    "cli-offload": {"build-metadata", "forecasting", "offload", "p2p-discovery",
                    "container-deployment-provider"},
}


@dataclass(frozen=True)
class Probe:
    method: str
    path: str
    recipe: str
    command: str
    status: int = 200
    response: Any = None
    headers: tuple[tuple[str, str], ...] = ()
    wire_path: str | None = None

    @property
    def key(self) -> tuple[str, str]:
        return self.method, self.path


FUNCTION = {"name": "echo", "image": "echo", "requestedExecutionMode": "EXTERNAL",
            "effectiveExecutionMode": "EXTERNAL"}
TRACE = {"schemaVersion": 1, "nodeId": "edge", "revision": 1, "provider": "oracle",
         "producedAt": "2026-12-12T10:00:00Z", "entries": []}

# Method + path is the identity: operationId is optional in the published API.
PROBES = [
    Probe("GET", "/v1/functions", "cli-core", "fn list", 200, [FUNCTION]),
    Probe("POST", "/v1/functions", "cli-core", "fn apply -f function.yaml", 201, FUNCTION),
    Probe("GET", "/v1/functions/{name}", "cli-core", "fn get echo", 200, FUNCTION),
    Probe("PATCH", "/v1/functions/{name}", "cli-core", "fn update echo -f patch.yaml", 200, FUNCTION),
    Probe("DELETE", "/v1/functions/{name}", "cli-core", "fn delete echo", 204),
    Probe("GET", "/v1/functions/{name}/replicas", "cli-offload", "fn replicas get echo", 200,
          {"name": "echo", "desiredReplicas": 2, "readyReplicas": 2}),
    Probe("PUT", "/v1/functions/{name}/replicas", "cli-offload", "fn replicas set echo 2", 200,
          {"function": "echo", "replicas": 2}),
    Probe("POST", "/v1/functions/{name}:invoke", "cli-offload",
          "invoke echo -d '{}' --metadata trace=ci --show-routing", 200,
          {"executionId": "e1", "status": "success", "output": "ok"},
          (("X-NanoFaaS-Execution-Node", "node-ci"),
           ("X-NanoFaaS-Offloaded", "http://peer-ci"),
           ("X-NanoFaaS-Terminal-Execution-Id", "terminal-ci"))),
    Probe("POST", "/v1/functions/{name}:enqueue", "cli-admin",
          "enqueue echo -d '{}' --trace-id t --idempotency-key ik --metadata trace=ci", 202,
          {"executionId": "e1", "status": "queued"}),
    Probe("GET", "/v1/executions/{executionId}", "cli-core", "exec get e1", 200,
          {"executionId": "e1", "status": "success", "output": "ok", "coldStart": False}),
    Probe("GET", "/modules/build-metadata", "cli-offload", "build-metadata", 200,
          {"version": "0.0.0", "revision": "ci", "dirty": False, "modules": [],
           "build": {"type": "jvm", "variant": "test", "optimization": "none",
                     "baseImages": {"builder": "builder", "runtime": "runtime"}},
           "runtime": {"architecture": "amd64", "kernelVersion": "test", "javaVersion": "25",
                       "vm": "test", "garbageCollectors": []}}),
    Probe("GET", "/v1/admin/forecasting/trace", "cli-offload", "forecast trace get", 200, {}),
    Probe("PUT", "/v1/admin/forecasting/trace", "cli-offload",
          "forecast trace replace --revision 0 trace.json", 200, {}),
    Probe("PUT", "/v1/admin/offload/one-shot/config", "cli-offload",
          "offload config --revision 0 -f config.json", 200, {}),
    Probe("PUT", "/v1/admin/offload/one-shot/profiles/{id}", "cli-offload",
          "offload profile profile-ci --revision 0 -f profile.json", 200, {},
          wire_path="/v1/admin/offload/one-shot/profiles/profile-ci"),
    Probe("GET", "/v1/admin/offload/one-shot/status", "cli-offload", "offload status", 200, {}),
    Probe("GET", "/v1/admin/offload/one-shot/epochs/{epoch}/events", "cli-offload",
          "offload events 7 --after 2 --limit 10", 200, {},
          wire_path="/v1/admin/offload/one-shot/epochs/7/events?after=2&limit=10"),
    Probe("POST", "/v1/admin/offload/one-shot/epochs/{epoch}/prepare", "cli-offload",
          "offload prepare 7 -f window.json", 200,
          {"status": "PREPARED", "readyReplicas": {}, "desiredReplicas": {}}),
    Probe("PUT", "/v1/admin/offload/one-shot/clock-health", "cli-offload",
          "offload clock-health -f clock.json", 200, {}),
    Probe("POST", "/v1/admin/offload/one-shot/drain-and-release", "cli-offload",
          "offload drain-and-release", 200, True),
    Probe("POST", "/v1/admin/offload/one-shot/sessions/{sessionId}/epochs/{epoch}/prepare",
          "cli-offload", "offload session prepare session-ci 7 -f logical.json", 200,
          {"status": "NEGOTIATED", "readyReplicas": {}, "desiredReplicas": {}}),
    Probe("POST", "/v1/admin/offload/one-shot/sessions/{sessionId}/epochs/{epoch}/activate",
          "cli-offload", "offload session activate session-ci 7", 200,
          {"status": "PREPARED", "readyReplicas": {}, "desiredReplicas": {}}),
    Probe("POST", "/v1/admin/offload/one-shot/sessions/{sessionId}/start", "cli-offload",
          "offload session start session-ci -f start.json", 200, {"started": True}),
    Probe("GET", "/v1/admin/p2p/information", "cli-offload", "p2p information", 200, {}),
    Probe("GET", "/v1/admin/p2p/peers/{id}/information", "cli-offload",
          "p2p information peer peer-ci", 200, {},
          wire_path="/v1/admin/p2p/peers/peer-ci/information"),
    Probe("GET", "/v1/admin/p2p/state", "cli-offload", "p2p state get", 200, {"state": "ACTIVE"}),
    Probe("PUT", "/v1/admin/p2p/state", "cli-offload", "p2p state set ISOLATED", 200,
          {"state": "ISOLATED"}),
    Probe("GET", "/v1/admin/p2p/peers", "cli-offload", "p2p peers list", 200, []),
    Probe("PUT", "/v1/admin/p2p/peers/{id}", "cli-offload",
          "p2p peers mode peer-ci FORCE_ACTIVE", 200, {"id": "peer-ci", "mode": "FORCE_ACTIVE"},
          wire_path="/v1/admin/p2p/peers/peer-ci"),
    Probe("GET", "/v1/admin/p2p/config", "cli-offload", "p2p config get", 200,
          {"effective": {}, "overrides": {}}),
    Probe("PATCH", "/v1/admin/p2p/config", "cli-offload",
          "p2p config patch '{\"maxNeighbors\":3}'", 200,
          {"effective": {"maxNeighbors": 3}, "overrides": {}}),
    Probe("DELETE", "/v1/admin/p2p/overrides", "cli-offload", "p2p overrides clear", 200,
          {"effective": {}, "overrides": {}}),
    Probe("GET", "/v1/admin/runtime-config", "cli-admin", "control-plane config get", 200,
          {"revision": 1, "namespaces": {}}),
    Probe("GET", "/v1/admin/runtime-config/{namespace}", "cli-admin",
          "control-plane config get scheduler", 200, {"revision": 1, "namespaces": {}}),
    Probe("PATCH", "/v1/admin/runtime-config/{namespace}", "cli-admin",
          "control-plane config patch scheduler -f runtime-config.yaml", 200,
          {"revision": 2, "effectiveConfig": {"revision": 2, "namespaces": {}},
           "appliedAt": "2026-12-12T10:00:00Z", "changeId": "ci", "warnings": []}),
    Probe("POST", "/v1/admin/runtime-config/{namespace}/validate", "cli-admin",
          "control-plane config validate scheduler -f runtime-config.yaml", 200, {"valid": True}),
]


def load_documents() -> dict[str, dict[str, Any]]:
    modules = ROOT / "platform/modules"
    documents = {
        "core": yaml.safe_load((ROOT / "openapi/core.yaml").read_text()),
        "deployment-provider": yaml.safe_load((modules / "deployment-provider/openapi.yaml").read_text()),
    }
    for path in sorted(modules.glob("*/openapi.yaml")):
        props = path.parent / "module.properties"
        if not props.is_file():
            continue
        module = next((line.split("=", 1)[1].strip() for line in props.read_text().splitlines()
                       if line.startswith("id=")), path.parent.name)
        documents[module] = yaml.safe_load(path.read_text()) or {}
    return documents


def selected_documents(recipe: str, documents: dict[str, dict[str, Any]]) -> dict[str, dict[str, Any]]:
    # Match composeControlPlaneOpenApi. The shared provider fragment is not a selectable module.
    selected = MODULES[recipe]
    available = {"core", *selected}
    if any(module.split("--", 1)[0].endswith("-deployment-provider") for module in selected):
        available.add("deployment-provider")
    return {name: doc for name, doc in documents.items() if name in available}


def route_keys(documents: dict[str, dict[str, Any]]) -> set[tuple[str, str]]:
    return {(method.upper(), path) for document in documents.values()
            for path, path_item in document.get("paths", {}).items()
            for method in path_item if method.lower() in METHODS}


def verify_overlays(documents: dict[str, dict[str, Any]]) -> None:
    expected = {
        "async-queue": ("invokeFunctionAsync", lambda patch: "202" in patch.get("responses", {})
                        and patch["responses"].get("501") is None),
        "sync-queue": ("invokeFunctionSync", lambda patch: "X-Queue-Reject-Reason" in
                        patch.get("responses", {}).get("429", {}).get("headers", {})),
        "offload": ("invokeFunctionSync", lambda patch: "X-NanoFaaS-Execution-Node" in
                    patch.get("responses", {}).get("200", {}).get("headers", {})),
    }
    for module, (operation_id, check) in expected.items():
        overlays = documents[module].get("x-nanofaas-overlays", [])
        matches = [item.get("patch", {}) for item in overlays if item.get("operationId") == operation_id]
        if len(matches) != 1 or not check(matches[0]):
            raise AssertionError(f"{module} OpenAPI overlay for {operation_id} is missing or incomplete")


def verify_route_matrix(documents: dict[str, dict[str, Any]]) -> None:
    source = route_keys(documents)
    probes = {probe.key: probe for probe in PROBES}
    if len(probes) != len(PROBES):
        raise AssertionError("duplicate method + path in CLI probe table")
    missing, extra = source - probes.keys(), probes.keys() - source
    if missing or extra:
        raise AssertionError(f"CLI/OpenAPI operation mismatch; missing={sorted(missing)}, extra={sorted(extra)}")

    for probe in PROBES:
        if probe.key not in route_keys(selected_documents(probe.recipe, documents)):
            raise AssertionError(f"{probe.recipe} has no source path for {probe.method} {probe.path}")
    verify_overlays(documents)


def recipe_archive(recipe: str) -> Path:
    folder = ROOT / "build/recipe-cli" / recipe
    report = json.loads((folder / "distribution.json").read_text())
    if set(report["modules"]) != MODULES[recipe]:
        raise AssertionError(f"{recipe} module selection mismatch: {report['modules']}")
    [component] = report["components"]
    if component.get("kind") != "cli":
        raise AssertionError(f"{recipe} has no CLI artifact")
    archive = folder / component["artifact"]
    if not archive.is_file():
        raise FileNotFoundError(archive)
    return archive


def extract_cli(recipe: str, temp: Path) -> Path:
    folder = temp / recipe
    folder.mkdir()
    with zipfile.ZipFile(recipe_archive(recipe)) as archive:
        archive.extractall(folder)
        for item in archive.infolist():
            if "/bin/" in item.filename and not item.is_dir():
                path = folder / item.filename
                path.chmod((item.external_attr >> 16) & 0o777)
    [launcher] = folder.glob("*/bin/nanofaas")
    return launcher


def capability_document(recipe: str, documents: dict[str, dict[str, Any]]) -> str:
    """Minimal mock capability document assembled from source fragments, never server jars."""
    paths: dict[str, dict[str, Any]] = {}
    for document in selected_documents(recipe, documents).values():
        for path, operations in document.get("paths", {}).items():
            paths.setdefault(path, {}).update(copy.deepcopy(operations))
    if "async-queue" in MODULES[recipe]:
        paths["/v1/functions/{name}:enqueue"]["post"].setdefault("responses", {})["202"] = {}
    return yaml.safe_dump({"openapi": "3.0.3", "info": {"title": "CLI probe", "version": "1"},
                           "paths": paths}, sort_keys=False)


class ProbeServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True

    def __init__(self) -> None:
        super().__init__(("127.0.0.1", 0), Handler)
        self.openapi = ""
        self.response: Any = None
        self.status = 200
        self.response_headers: tuple[tuple[str, str], ...] = ()
        self.requests: list[tuple[str, str, dict[str, str], bytes]] = []


class Handler(BaseHTTPRequestHandler):
    server: ProbeServer

    def log_message(self, fmt: str, *args: Any) -> None:
        return

    def do_GET(self) -> None: self.reply()
    def do_POST(self) -> None: self.reply()
    def do_PUT(self) -> None: self.reply()
    def do_PATCH(self) -> None: self.reply()
    def do_DELETE(self) -> None: self.reply()

    def reply(self) -> None:
        body = self.rfile.read(int(self.headers.get("Content-Length", "0")))
        if urlsplit(self.path).path == "/gateway/openapi.yaml":
            data, status, headers = self.server.openapi.encode(), 200, (("Content-Type", "application/yaml"),)
        else:
            self.server.requests.append((self.command, self.path, dict(self.headers.items()), body))
            data = b"" if self.server.status == 204 else json.dumps(self.server.response).encode()
            status = self.server.status
            headers = (("Content-Type", "application/json"), *self.server.response_headers)
        self.send_response(status)
        self.send_header("Content-Length", str(len(data)))
        for name, value in headers:
            self.send_header(name, value)
        self.end_headers()
        if data:
            self.wfile.write(data)


def fixtures(folder: Path) -> None:
    values = {
        "function.yaml": '{"name":"echo","image":"echo","executionMode":"EXTERNAL","endpointUrl":"http://worker/invoke"}\n',
        "patch.yaml": "concurrency: 2\n",
        "trace.json": json.dumps(TRACE),
        "config.json": json.dumps({"schemaVersion": 1}),
        "profile.json": json.dumps({"profileId": "profile-ci"}),
        "window.json": json.dumps({"startsAt": "2026-12-12T10:00:00Z", "endsAt": "2026-12-12T10:05:00Z"}),
        "clock.json": json.dumps({"offset": "PT0S", "measuredAt": "2026-12-12T10:00:00Z"}),
        "logical.json": json.dumps({"startsAt": "2026-12-12T10:00:00Z", "endsAt": "2026-12-12T10:05:00Z",
                                     "activationDelay": "PT1S"}),
        "start.json": json.dumps({"firstEpoch": 0, "activationDelay": "PT1S"}),
        "runtime-config.yaml": "expectedRevision: 1\nvalues:\n  strategy: shared-queue\n",
    }
    for name, value in values.items():
        (folder / name).write_text(value)


def resolved_path(probe: Probe) -> str:
    path = probe.path
    for name, value in {"{name}": "echo", "{executionId}": "e1", "{namespace}": "scheduler",
                        "{id}": "profile-ci", "{epoch}": "7", "{sessionId}": "session-ci"}.items():
        path = path.replace(name, value)
    return probe.wire_path or path


def verify_request(probe: Probe, request: tuple[str, str, dict[str, str], bytes], result: subprocess.CompletedProcess[str],
                   folder: Path) -> None:
    method, path, headers, body = request
    expected_path = "/gateway" + resolved_path(probe)
    if (method, path) != (probe.method, expected_path):
        raise AssertionError(f"expected {(probe.method, expected_path)}, got {(method, path)}")
    h = {key.lower(): value for key, value in headers.items()}
    if probe.path.endswith(":invoke"):
        payload = json.loads(body)
        if payload.get("input") != {} or payload.get("metadata", {}).get("trace") != "ci":
            raise AssertionError(f"invoke body omitted input/metadata: {payload}")
        if "X-NanoFaaS-Execution-Node: node-ci" not in result.stderr:
            raise AssertionError(f"--show-routing omitted response headers: {result.stderr}")
    if probe.path.endswith(":enqueue"):
        payload = json.loads(body)
        if payload.get("input") != {} or payload.get("metadata", {}).get("trace") != "ci":
            raise AssertionError(f"enqueue body omitted input/metadata: {payload}")
        if h.get("idempotency-key") != "ik" or h.get("x-trace-id") != "t":
            raise AssertionError(f"enqueue headers missing: {headers}")
    if (probe.method == "PUT" and probe.path.endswith("forecasting/trace")) \
            or probe.path.endswith("one-shot/config"):
        if h.get("if-match") != "0":
            raise AssertionError(f"revision header missing: {headers}")
    if probe.path.endswith("one-shot/profiles/{id}"):
        expected = "sha256:" + hashlib.sha256((folder / "profile.json").read_bytes()).hexdigest()
        if h.get("if-match") != "0" or h.get("x-content-sha256") != expected:
            raise AssertionError(f"profile headers missing or incorrect: {headers}")
        if json.loads(body).get("profileId") != "profile-ci":
            raise AssertionError(f"profile body mismatch: {body!r}")


def verify_enqueue_overload(server: ProbeServer, launcher: Path, url: str, folder: Path) -> None:
    server.openapi = capability_document("cli-admin", load_documents())
    server.response, server.status = {"error": "full"}, 429
    server.response_headers = (("Retry-After", "3"),)
    server.requests.clear()
    result = subprocess.run([str(launcher), "--endpoint", url, "enqueue", "echo", "-d", "{}"],
                            cwd=folder, capture_output=True, text=True, timeout=30)
    if result.returncode != 1 or "Retry-After: 3" not in result.stderr:
        raise AssertionError(f"enqueue Retry-After diagnostic missing: {result.stderr}")
    if [(m, p) for m, p, _, _ in server.requests] != [("POST", "/gateway/v1/functions/echo:enqueue")]:
        raise AssertionError(f"enqueue overload route mismatch: {server.requests}")


def run() -> None:
    documents = load_documents()
    verify_route_matrix(documents)
    with tempfile.TemporaryDirectory(prefix="cli-api-probe-") as temp_name:
        folder = Path(temp_name)
        fixtures(folder)
        launchers = {recipe: extract_cli(recipe, folder) for recipe in MODULES}
        server = ProbeServer()
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        url = f"http://127.0.0.1:{server.server_port}/gateway/"
        try:
            for probe in PROBES:
                server.openapi = capability_document(probe.recipe, documents)
                server.response, server.status = probe.response, probe.status
                server.response_headers = probe.headers
                server.requests.clear()
                result = subprocess.run([str(launchers[probe.recipe]), "--endpoint", url,
                                         *shlex.split(probe.command)], cwd=folder, capture_output=True,
                                        text=True, timeout=30)
                calls = [(m, p) for m, p, _, _ in server.requests]
                if result.returncode != 0 or len(server.requests) != 1:
                    raise AssertionError(f"{probe.recipe} {probe.command}: exit={result.returncode}, calls={calls}\n"
                                         f"stdout:\n{result.stdout}\nstderr:\n{result.stderr}")
                verify_request(probe, server.requests[0], result, folder)
                print(f"verified {probe.recipe}: {probe.method} {probe.path}")
            verify_enqueue_overload(server, launchers["cli-admin"], url, folder)
        finally:
            server.shutdown()
            server.server_close()
            thread.join(timeout=5)
    print(f"verified {len(PROBES)} operations and module overlays")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--validate-only", action="store_true", help="compare probe routes with source OpenAPI")
    if parser.parse_args().validate_only:
        documents = load_documents()
        verify_route_matrix(documents)
        print(f"validated {len(PROBES)} source operations and module overlays")
    else:
        run()


if __name__ == "__main__":
    main()
