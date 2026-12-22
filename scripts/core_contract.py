"""Run the public core profile against one disposable NanoFaaS endpoint."""
import argparse
from contextlib import contextmanager
from hashlib import sha256
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
from pathlib import Path
import re
import threading
from urllib.error import HTTPError
from urllib.request import build_opener, HTTPRedirectHandler, ProxyHandler, Request
from uuid import uuid4

MARKER = "X-NanoFaaS-Function-Status"
EXPECTED = {
    "missing": [404, "FUNCTION_NOT_FOUND"],
    "register": 201,
    "duplicate": [409, "FUNCTION_ALREADY_EXISTS"],
    "invoke": [202, "true", "success", 202, "text/plain", "hello"],
    "patchAtLimit": [200, 300000],
    "patchTimeout": [400, "VALIDATION_ERROR"],
    "patchExternalImage": [400, "BAD_REQUEST"],
    "patchExternalEnv": [400, "BAD_REQUEST"],
    "afterRejectedPatch": [200, 300000, "false"],
    "delete": 204,
    "afterDelete": [404, "FUNCTION_NOT_FOUND"],
}


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


CLIENT = build_opener(ProxyHandler({}), NoRedirect())


def send_json(path, data=None, method=None, headers=None, *, base_url, response_header=MARKER):
    raw = json.dumps(data).encode() if data is not None else None
    req = Request(base_url.rstrip("/") + path, data=raw, method=method,
                  headers={"Content-Type": "application/json", **(headers or {})})
    try:
        response = CLIENT.open(req, timeout=8)
    except HTTPError as error:
        response = error
    with response:
        raw = response.read()
        return response.status, json.loads(raw) if raw else None, response.headers.get(response_header)


class Echo(BaseHTTPRequestHandler):
    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        self.send_response(202)
        self.send_header("Content-Type", "text/plain")
        self.send_header(MARKER, "true")
        self.end_headers()
        self.wfile.write(json.dumps(body["input"]).encode())


@contextmanager
def echo_url(url=None):
    if url:
        yield url
        return
    with HTTPServer(("127.0.0.1", 0), Echo) as worker:
        thread = threading.Thread(target=worker.serve_forever, daemon=True)
        thread.start()
        try:
            yield f"http://127.0.0.1:{worker.server_port}/invoke"
        finally:
            worker.shutdown()
            thread.join()


def exercise(send, upstream, actual, while_registered=None):
    name = "probe-" + uuid4().hex
    root = "/v1/functions"
    path = root + "/" + name
    spec = {"name": name, "image": "unused", "executionMode": "EXTERNAL",
            "endpointUrl": upstream, "maxRetries": 0}
    status, body, _ = send(path)
    actual["missing"] = [status, (body or {}).get("error")]
    if actual["missing"] != EXPECTED["missing"]:
        return
    actual["register"] = send(root, spec)[0]
    if actual["register"] != 201:
        return
    try:
        status, body, _ = send(root, spec)
        actual["duplicate"] = [status, (body or {}).get("error")]
        status, body, marker = send(path + ":invoke", {"input": "hello"})
        body = body or {}
        headers = {k.lower(): v for k, v in (body.get("headers") or {}).items()}
        actual["invoke"] = [status, marker, body.get("status"), body.get("statusCode"),
                            headers.get("content-type"), body.get("output")]
        status, body, _ = send(path, {"timeoutMs": 300000}, method="PATCH")
        actual["patchAtLimit"] = [status, (body or {}).get("timeoutMs")]
        status, body, _ = send(path, {"timeoutMs": 300001}, method="PATCH")
        actual["patchTimeout"] = [status, (body or {}).get("error")]
        for key, patch in (("patchExternalImage", {"image": "example:v2"}),
                           ("patchExternalEnv", {"env": {}})):
            status, body, _ = send(path, {**patch, "timeoutMs": 1}, method="PATCH")
            actual[key] = [status, (body or {}).get("error")]
        status, body, pending = send(path, response_header="X-Nanofaas-Update-Pending")
        actual["afterRejectedPatch"] = [status, (body or {}).get("timeoutMs"), pending]
        if while_registered:
            while_registered(name)
    finally:
        actual["delete"] = send(path, method="DELETE")[0]
    status, body, _ = send(path)
    actual["afterDelete"] = [status, (body or {}).get("error")]


def verdict(actual, target_revision):
    cases = [{"id": key, "expected": expected, "actual": actual.get(key),
              "passed": key in actual and actual[key] == expected}
             for key, expected in EXPECTED.items()]
    return {"profile": "core", "targetRevision": target_revision,
            "suiteSha256": sha256(Path(__file__).read_bytes()).hexdigest(),
            "cases": cases, "passed": all(case["passed"] for case in cases)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", required=True)
    parser.add_argument("--target-revision", required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--upstream-url")
    args = parser.parse_args()
    if not re.fullmatch("[0-9a-f]{40}", args.target_revision):
        parser.error("target revision must be a full Git SHA")
    actual = {}
    with args.output.open("x", encoding="utf-8") as output:
        try:
            with echo_url(args.upstream_url) as upstream:
                exercise(lambda *a, **kw: send_json(*a, **kw, base_url=args.base_url),
                         upstream, actual)
            report = verdict(actual, args.target_revision)
        except (OSError, ValueError, AttributeError) as error:
            report = dict(verdict(actual, args.target_revision), passed=False, error=str(error))
        json.dump(report, output, indent=2)
    if not report["passed"]:
        failed = [case["id"] for case in report["cases"] if not case["passed"]]
        raise SystemExit(f"core contract failed: {failed}; see {args.output}")


if __name__ == "__main__":
    main()
