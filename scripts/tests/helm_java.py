"""Explicit integration suite, run with JAVA_CORE and JAVA_QUEUES set to JARs or native binaries."""

import http.client
import json
import os
from pathlib import Path
import subprocess
import time

import pytest

from test_helm_rust import PORTS, QUEUES, deployment_inputs, override_settings, render_deployment


def request(port, path, body=None):
    connection = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
    try:
        connection.request("GET" if body is None else "POST", path, body, {"Content-Type": "application/json"})
        response = connection.getresponse()
        return response.status, response.read()
    finally:
        connection.close()


@pytest.mark.parametrize("tier", ["CORE", "QUEUES"])
@pytest.mark.parametrize("http_port,management,ingress", PORTS)
def test_java_rendered_config(tmp_path, tier, http_port, management, ingress):
    artifact = Path(os.environ[f"JAVA_{tier}"]).resolve(strict=True)
    queues = tier == "QUEUES"
    # Include the read-only probe's runtime-config module only in the queue test artifact.
    values = {"runtime": "java", "modules": [*QUEUES, "runtime-config"] if queues else []}
    strategy = "shared-queue" if queues and http_port == 18080 else ""
    if queues:
        values["extraEnv"] = [{"name": "NANOFAAS_ADMIN_RUNTIMECONFIG_ENABLED", "value": "true"}]
    rendered = render_deployment(tmp_path, values, *override_settings(http_port, management, ingress, strategy))
    args, env = deployment_inputs(rendered)
    assert env["NANOFAAS_REGISTRY_PATH"] == "/var/lib/nanofaas/functions.json"
    env.update(NANOFAAS_REGISTRY_PATH=str(tmp_path / "functions.json"), PATH=os.environ["PATH"],
               SERVER_ADDRESS="127.0.0.1", MANAGEMENT_SERVER_ADDRESS="127.0.0.1")
    cmd = [Path(os.environ["JAVA_HOME"]) / "bin" / "java", "-jar", artifact] if artifact.suffix == ".jar" else [artifact]
    with subprocess.Popen([*cmd, *args], env=env, cwd=tmp_path) as server:
        try:
            deadline = time.monotonic() + 60
            while time.monotonic() < deadline:
                assert server.poll() is None, "control plane exited during startup"
                try:
                    if request(management, "/actuator/health/readiness")[0] == 200:
                        break
                except OSError:
                    pass
                time.sleep(0.2)
            else:
                pytest.fail("readiness probe timed out")
            # A real invocation on an unknown function proves both sides of the ingress limit.
            for size, expected in [(ingress, 404), (ingress + 1, 413)]:
                status, body = request(http_port, "/v1/functions/missing:invoke", b'{"input":"x"}'.ljust(size))
                assert status == expected, (size, status, body[:300])
            if queues:
                status, body = request(http_port, "/v1/admin/runtime-config/scheduler")
                assert status == 200, body
                assert json.loads(body)["strategy"] == (strategy or "per-function")
        finally:
            server.terminate()
            try:
                server.wait(timeout=10)
            except subprocess.TimeoutExpired:
                server.kill()
