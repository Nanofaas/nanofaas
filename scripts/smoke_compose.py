"""Exercise an assembled demo locally without exposing ports or the Docker socket."""
import argparse
import json
from pathlib import Path
import subprocess
import uuid

import yaml


ROOT = Path(__file__).resolve().parents[1]
# The Rust local provider discovers existing replicas on startup, even for
# EXTERNAL functions. This read-only fixture never contacts a Docker daemon.
INVENTORY = """
from http.server import BaseHTTPRequestHandler
import os, socketserver

class Inventory(BaseHTTPRequestHandler):
    def address_string(self):
        return "fixture"

    def do_GET(self):
        if self.path == "/version":
            body = b'{"ApiVersion":"1.44"}'
        elif self.path.split("?")[0] == "/v1.44/containers/json":
            body = b'[]'
        else:
            self.send_error(404)
            return
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

with socketserver.UnixStreamServer("/fixture/engine.sock", Inventory) as server:
    os.chmod("/fixture/engine.sock", 0o666)
    server.serve_forever()
"""

CLIENT = """
import json, time, urllib.request as http

def call(path="", payload=None):
    raw = json.dumps(payload).encode() if payload is not None else None
    request = http.Request("http://control-plane:8080/v1/functions" + path, raw,
                           {"Content-Type": "application/json"})
    with http.urlopen(request, timeout=10) as response:
        return json.load(response)

for attempt in range(90):
    try:
        call()
        with http.urlopen("http://worker:8080/health", timeout=2):
            break
    except OSError:
        time.sleep(0.5)
else:
    raise RuntimeError("control plane or function unavailable")

call(payload={"name": "words", "image": "unused", "executionMode": "EXTERNAL",
              "endpointUrl": "http://worker:8080/invoke"})
result = call("/words:invoke", {"input": {"text": "hello nano hello"}})
if result.get("status") != "success" or result["output"]["wordCount"] != 3 or result["output"]["uniqueWords"] != 2:
    raise RuntimeError(result)
print(result["output"])
"""


def smoke_config(role, images, probe):
    compose = yaml.safe_load((ROOT / "deploy/compose/compose.yaml").read_text())
    server = compose["services"]["control-plane"]
    env = {"NANOFAAS_REGISTRY_PATH": "/tmp/functions.json"}
    if role == "java":
        env.update({k: v for k, v in server["environment"].items() if k != "NANOFAAS_REGISTRY_PATH"})
    config = {
        "networks": {"default": {"internal": True}},
        "services": {
            "control-plane": {"image": images[role], "environment": env},
            "worker": {"image": images["java-lite"]},
            "probe": {"image": probe, "entrypoint": ["python3", "-c", CLIENT]},
        },
    }
    if role == "rust":
        env.update(NANOFAAS_CONTAINERLOCAL_RUNTIMEADAPTER="docker-java",
                   DOCKER_HOST="unix:///fixture/engine.sock")
        config["volumes"] = {"fixture": {}}
        config["services"]["inventory"] = {
            "image": probe, "entrypoint": ["python3", "-c", INVENTORY],
            "volumes": ["fixture:/fixture"], "network_mode": "none",
            "healthcheck": {"test": ["CMD-SHELL", "test -S /fixture/engine.sock"],
                            "interval": "1s", "retries": 10},
        }
        config["services"]["control-plane"].update(
            volumes=["fixture:/fixture:ro"],
            depends_on={"inventory": {"condition": "service_healthy"}})
    return config


def image_id(reference):
    return subprocess.check_output(["docker", "image", "inspect", "--format", "{{.Id}}", reference],
                                   text=True).strip()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("distribution", type=Path)
    parser.add_argument("--probe", default="python:3.12-alpine", help="local image with python3")
    args = parser.parse_args()
    report = json.loads(args.distribution.read_text())
    images = {}
    for component in report["components"]:
        image = component["image"]
        if image["status"] != "built" or image_id(image["reference"]) != image["id"]:
            raise ValueError(f"unverified image {image['reference']}")
        images[component["sdk"]] = image["id"]
    role, = set(images) & {"java", "rust"}
    document = json.dumps(smoke_config(role, images, image_id(args.probe)))
    project = "nf-smoke-" + uuid.uuid4().hex[:12]
    command = ["docker", "compose", "-p", project, "-f", "-"]
    print(project, role, flush=True)
    try:
        subprocess.run(command + ["up", "--pull", "never", "--no-build",
                                  "--exit-code-from", "probe"], input=document,
                       text=True, timeout=100, check=True)
    finally:
        subprocess.run(command + ["down", "--volumes", "--timeout", "5"], input=document, text=True,
                       timeout=40, check=True)


if __name__ == "__main__":
    main()
