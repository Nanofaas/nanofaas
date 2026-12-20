"""Run the BOM matrix on Linux in a disposable environment with isolated loopback."""
import argparse
from contextlib import contextmanager
from hashlib import sha256
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
import os
from pathlib import Path
import subprocess
import tempfile
import threading
import time
from urllib.error import HTTPError
from urllib.request import build_opener, ProxyHandler, Request

import yaml

from admin_contract import MODULES, check_document, probe_admin
from compare_profile import compare_profile, contract, verify_matrix


ROOT = Path(__file__).resolve().parents[1]
API = "http://127.0.0.1:8080"
CLIENT = build_opener(ProxyHandler({}))
MARKER = "X-NanoFaaS-Function-Status"


class Echo(BaseHTTPRequestHandler):
    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        self.send_response(202)
        self.send_header("Content-Type", "text/plain")
        self.send_header(MARKER, "true")
        self.end_headers()
        # The SDK serializes even scalar handler output as JSON.
        self.wfile.write(json.dumps(body["input"]).encode())


def request(path, data=None, method=None):
    return send_json("/v1/functions" + path, data, method)


def send_json(path, data=None, method=None, headers=None):
    raw = json.dumps(data).encode() if data is not None else None
    req = Request(API + path, data=raw, method=method,
                  headers={"Content-Type": "application/json", **(headers or {})})
    try:
        response = CLIENT.open(req, timeout=8)
    except HTTPError as e:
        response = e
    with response:
        body = response.read()
        return response.status, json.loads(body) if body else None, response.headers.get(MARKER)


def probe(cli, worker, modules):
    status, items, _ = request("")
    http = {"list": [status, items]}
    for key, path in [("missing", "/missing"), ("replicas", "/missing/replicas")]:
        status, body, _ = request(path)
        http[key] = [status, body.get("error")]
    status, body, _ = request("/missing/replicas", {"replicas": 1}, method="PUT")
    http["setReplicas"] = [status, body.get("error")]
    http["register"] = request("", {
        "name": "echo", "image": "unused", "executionMode": "EXTERNAL",
        "endpointUrl": f"http://127.0.0.1:{worker.server_port}/invoke",
    })[0]
    status, body, marker = request("/echo:invoke", {"input": "hello"})
    headers = {k.lower(): v for k, v in (body.get("headers") or {}).items()}
    http["invoke"] = [status, marker, body.get("status"), body.get("statusCode"),
                      headers.get("content-type"), body.get("output")]
    status, body, _ = request("/echo", {"timeoutMs": 300000}, method="PATCH")
    http["patchAtLimit"] = [status, body.get("timeoutMs")]
    status, body, _ = request("/echo", {"timeoutMs": 300001}, method="PATCH")
    http["patchTimeout"] = [status, body.get("error")]
    status, body, _ = request("/echo")
    http["afterRejectedPatch"] = [status, body.get("timeoutMs")]
    result = subprocess.run([cli, "--endpoint", API, "fn", "list"], capture_output=True,
                            text=True, timeout=20)
    if "async-queue" in modules:
        status, body, _ = request("/echo:enqueue", {"input": "hello"})
        body = body if isinstance(body, dict) else {}
        execution_id = body.get("executionId")
        http["enqueue"] = [status, body.get("status"), isinstance(execution_id, str) and bool(execution_id)]
    return http, [result.returncode, result.stdout, result.stderr]


def verify_distribution(root, recipe, role, pin, revision):
    output = root / "build/recipes" / recipe.stem
    report = json.loads((output / "distribution.json").read_text())
    source = report["source"]
    if (source["revision"] != revision or source["dirty"] is not False
            or report["recipe"]["name"] != recipe.stem
            or report["recipe"]["sha256"] != sha256(recipe.read_bytes()).hexdigest()):
        raise ValueError(f"{recipe}: stale distribution")
    components = report["components"]
    if sorted(c["kind"] for c in components) != ["cli", "control-plane"]:
        raise ValueError(f"{recipe}: expected one server and one CLI")
    files = set()
    for component in components:
        src = component["source"]
        if (component["sdk"] != role or src["revision"] != pin["rev"] or src["dirty"] is not False
                or src["origin"] != pin["git"] or src["version"] != pin["version"]):
            raise ValueError(f"{recipe}: unexpected {role} component")
        for record in component["files"]:
            path = output / record["path"]
            if (path.is_symlink() or not path.resolve().is_relative_to(output.resolve())
                    or sha256(path.read_bytes()).hexdigest() != record["sha256"]):
                raise ValueError(f"invalid artifact: {path}")
            files.add(record["path"])
    cli = next(c for c in components if c["kind"] == "cli")
    required = ({"control-plane/app.jar", "control-plane/jvm.options", "control-plane/launch.args",
                 cli["artifact"]} if role == "java" else {"control-plane/nanofaas-control-plane", "cli/nanofaas"})
    if not required <= files:
        raise ValueError(f"{recipe}: missing checksums")
    return output, report["modules"], cli["artifact"]


@contextmanager
def running(command, plane, work, role, modules, enabled):
    # A fresh catalog for every launch, including the second run of a selected pair.
    mode = "enabled" if enabled else "disabled"
    env = dict(os.environ, NANOFAAS_REGISTRY_PATH=f"{work}/{mode}.json")
    flags = []
    switch = str(enabled).lower()
    if "runtime-config" in modules:
        flags.append(f"--nanofaas.admin.runtime-config.enabled={switch}")
    if "forecasting" in modules:
        flags += [f"--nanofaas.forecasting.enabled={switch}", "--nanofaas.forecasting.node-id=edge",
                  "--nanofaas.forecasting.window=10s", "--nanofaas.forecasting.max-age=1m",
                  "--nanofaas.forecasting.provider=oracle"]
    if "p2p-discovery" in modules:
        flags += [f"--nanofaas.p2p.enabled={switch}", f"--nanofaas.p2p.admin.enabled={switch}",
                  "--nanofaas.p2p.node-id=edge", "--nanofaas.p2p.external-host=127.0.0.1",
                  f"--nanofaas.p2p.state-file={work}/p2p.yaml"]
    with subprocess.Popen([*command, *flags], cwd=plane, env=env) as server:
        try:
            for _ in range(120):
                if server.poll() is not None:
                    raise RuntimeError(f"{role}: server stopped")
                try:
                    with CLIENT.open(API + "/openapi.yaml", timeout=3) as response:
                        schema = yaml.safe_load(response)
                    break
                except OSError:
                    time.sleep(.5)
            else:
                raise TimeoutError(f"{role}: no OpenAPI response")
            check_document(schema, modules)
            yield schema
        finally:
            server.terminate()
            try:
                server.wait(timeout=15)
            except subprocess.TimeoutExpired:
                server.kill()


def capture_profile(root, recipe, role, pin, revision):
    output, modules, artifact = verify_distribution(root, recipe, role, pin, revision)
    plane = output / "control-plane"
    runtime_config = "runtime-config" in modules
    report = {}
    with tempfile.TemporaryDirectory() as work, HTTPServer(("127.0.0.1", 0), Echo) as worker:
        if role == "java":
            subprocess.run(["jar", "xf", output / artifact], cwd=work, check=True)
            cli, = Path(work).glob("*/bin/nanofaas")
            # jar extracts the wrapper and its Gradle launcher without execute bits.
            cli.chmod(0o700)
            cli.with_name("nanofaas-cli").chmod(0o700)
            command = ["java", "@jvm.options", "@launch.args"]
        else:
            cli = output / "cli/nanofaas"
            command = [plane / "nanofaas-control-plane"]
        if sorted(modules) != sorted(yaml.safe_load(recipe.read_text())["controlPlane"]["modules"]):
            raise ValueError(f"{recipe}: unexpected module selection")
        with running(command, plane, work, role, modules, False) as schema:
            threading.Thread(target=worker.serve_forever, daemon=True).start()
            try:
                http, result = probe(cli, worker, modules)
                http["adminDisabled"] = probe_admin(send_json, modules, False)
            finally:
                worker.shutdown()
        if runtime_config or MODULES.intersection(modules):
            with running(command, plane, work, role, modules, True) as active:
                if contract(active) != contract(schema):
                    raise ValueError(f"{role}: runtime switches changed the compiled OpenAPI")
                http["adminEnabled"] = probe_admin(send_json, modules, True)
                if runtime_config:
                    status, body, _ = send_json("/v1/admin/runtime-config")
                    http["runtimeConfigStatus"] = status
                    report["runtimeConfigResponse"] = body
                    if status == 200 and isinstance(body, dict):
                        namespaces = body.get("namespaces")
                        scheduler = namespaces.get("scheduler") if isinstance(namespaces, dict) else None
                        if isinstance(scheduler, dict):
                            available = scheduler.get("available")
                            scheduler = {
                                "strategy": scheduler.get("strategy"),
                                "available": sorted(available) if isinstance(available, list)
                                and all(isinstance(item, str) for item in available) else available,
                                "persistence": scheduler.get("persistence"),
                            }
                        http["runtimeConfig"] = {
                            "revision": body.get("revision"),
                            "namespaces": sorted(namespaces) if isinstance(namespaces, dict) else None,
                            "scheduler": scheduler,
                        }
                    config = subprocess.run(
                        [cli, "--endpoint", API, "control-plane", "config", "get"],
                        capture_output=True, text=True, timeout=20,
                    )
                    report["runtimeConfigCli"] = config.returncode
                    report["runtimeConfigCliOutput"] = [config.stdout, config.stderr]
        return dict(role=role, revision=revision, modules=modules, openapi=schema,
                    http=http, cli=result, **report)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--previous-bom", type=Path, required=True)
    args = parser.parse_args()
    previous = yaml.safe_load(args.previous_bom.read_text())["profiles"]
    bom = yaml.safe_load((ROOT / "bom.yaml").read_text())
    revision = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()
    results = {}
    reports = ROOT / "build/profiles"
    reports.mkdir(parents=True, exist_ok=True)
    for name, pair in bom["profiles"].items():
        paths = []
        for role in ("java", "rust"):
            recipe = ROOT / pair[role]
            report = capture_profile(ROOT, recipe, role, bom["sources"][role], revision)
            path = reports / f"{recipe.stem}.json"
            path.write_text(json.dumps(report, indent=2))
            paths.append(path)
        results[name] = compare_profile(*paths)
    failures = verify_matrix(previous, bom["profiles"], results)
    print(json.dumps({"profiles": list(results), "failures": failures}, indent=2))
    if failures:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
