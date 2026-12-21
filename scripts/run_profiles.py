"""Run the BOM matrix on Linux in a disposable environment with isolated loopback."""
import argparse
from contextlib import contextmanager
from hashlib import sha256
from functools import partial
import json
import os
from pathlib import Path
import subprocess
import tempfile
import time
import core_contract

import yaml

from admin_contract import MODULES, check_document, probe_admin
from compare_profile import compare_profile, contract, verify_matrix


ROOT = Path(__file__).resolve().parents[1]
API = "http://127.0.0.1:8080"
CLIENT = core_contract.CLIENT
send_json = partial(core_contract.send_json, base_url=API)


def probe(cli, modules):
    status, items, _ = send_json("/v1/functions")
    http = {"list": [status, items]}
    replicas = "/v1/functions/missing/replicas"
    status, body, _ = send_json(replicas)
    http["replicas"] = [status, body.get("error")]
    status, body, _ = send_json(replicas, {"replicas": 1}, method="PUT")
    http["setReplicas"] = [status, body.get("error")]
    cli_result = []

    def check_cli_and_queue(name):
        result = subprocess.run([cli, "--endpoint", API, "fn", "list"], capture_output=True,
                                text=True, timeout=20)
        cli_result.extend([result.returncode, result.stdout.replace(name, "echo"), result.stderr])
        if "async-queue" in modules:
            status, body, _ = send_json(f"/v1/functions/{name}:enqueue", {"input": "hello"})
            execution_id = (body or {}).get("executionId")
            http["enqueue"] = [status, (body or {}).get("status"),
                               isinstance(execution_id, str) and bool(execution_id)]

    with core_contract.echo_url() as upstream:
        core_contract.exercise(send_json, upstream, http, check_cli_and_queue)
    return http, cli_result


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
    with tempfile.TemporaryDirectory() as work:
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
            http, result = probe(cli, modules)
            report["core"] = core_contract.verdict(http, pin["rev"])
            http["adminDisabled"] = probe_admin(send_json, modules, False)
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
    parser.add_argument("--profile", help="Run one declared pair while checking the entire baseline")
    args = parser.parse_args()
    previous = yaml.safe_load(args.previous_bom.read_text())["profiles"]
    bom = yaml.safe_load((ROOT / "bom.yaml").read_text())
    if args.profile is not None and args.profile not in bom["profiles"]:
        parser.error(f"unknown profile: {args.profile}")
    revision = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()
    results = {}
    reports = ROOT / "build/profiles"
    reports.mkdir(parents=True, exist_ok=True)
    for name, pair in bom["profiles"].items():
        if args.profile is not None and name != args.profile:
            continue
        paths = []
        for role in ("java", "rust"):
            recipe = ROOT / pair[role]
            report = capture_profile(ROOT, recipe, role, bom["sources"][role], revision)
            path = reports / f"{recipe.stem}.json"
            path.write_text(json.dumps(report, indent=2))
            paths.append(path)
        results[name] = compare_profile(*paths)
    failures = verify_matrix(previous, bom["profiles"], results, profile=args.profile)
    print(json.dumps({"profiles": list(results), "failures": failures}, indent=2))
    if failures:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
