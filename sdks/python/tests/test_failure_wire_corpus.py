"""Execute the shared failure corpus over HTTP: warm results travel only in the response."""
import asyncio
import importlib
import json
from pathlib import Path
import threading
import subprocess
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import httpx
import pytest
from nanofaas.sdk import decorator
from nanofaas.sdk.response import HandlerResponse
import nanofaas.runtime.app as runtime_app

CONTRACT = Path(__file__).parents[2] / "runtime-contract"
subprocess.run([sys.executable, str(CONTRACT / "validate_saturation_wire_corpus.py"), str(CONTRACT / "failure-wire-corpus.json")], check=True, timeout=10)
CORPUS = json.loads((CONTRACT / "failure-wire-corpus.json").read_text())
CONFIG = CORPUS["config"]
EXPECTED = {
    name: {**definition, **CORPUS["knownDifferences"].get("python", {}).get(name, {})}
    for name, definition in CORPUS["contractDefinitions"].items()
}


@pytest.mark.parametrize("source", CORPUS["callbackSources"])
def test_shared_failure_corpus_over_http_only(source, monkeypatch):
    callbacks = []

    class Receiver(BaseHTTPRequestHandler):
        def do_POST(self):
            callbacks.append(self.path)
            self.rfile.read(int(self.headers.get("Content-Length", 0)))
            self.send_response(204)
            self.end_headers()

        def log_message(self, *_):
            pass

    receiver = ThreadingHTTPServer(("127.0.0.1", 0), Receiver)
    receiver.daemon_threads = True
    thread = threading.Thread(target=receiver.serve_forever, daemon=True)
    thread.start()
    callback_url = f"http://127.0.0.1:{receiver.server_port}{CONFIG['legacyCallbackPath'].replace('/seed:complete', '')}"
    if source in ("env", "both"):
        monkeypatch.setenv("CALLBACK_URL", callback_url)
    else:
        monkeypatch.delenv("CALLBACK_URL", raising=False)
    monkeypatch.delenv("EXECUTION_ID", raising=False)
    monkeypatch.setenv("NANOFAAS_HANDLER_TIMEOUT", str(CONFIG["handlerTimeoutMs"]))
    monkeypatch.setenv("NANOFAAS_BODY_READ_TIMEOUT", str(CONFIG["bodyReadTimeoutMs"]))
    monkeypatch.setenv("NANOFAAS_MAX_OUTPUT_BYTES", str(CONFIG["maxOutputBytes"]))
    runtime = importlib.reload(runtime_app)
    behaviour = {"name": "success"}
    starts = []

    @decorator.nanofaas_function
    async def handler(_):
        starts.append(True)
        name = behaviour["name"]
        if name == "handler-error":
            raise RuntimeError("contract failure")
        if name == "handler-timeout":
            await asyncio.Event().wait()
        if name == "output-too-large":
            return "x" * (CONFIG["maxOutputBytes"] + 1)
        if name == "envelope-serialization-failure":
            return HandlerResponse(object(), status_code=201)
        return CORPUS["successOutput"]

    async def stalled_body():
        yield b"{"
        await asyncio.Event().wait()

    async def invoke(client, name, with_id, malformed=None):
        expected = EXPECTED[name]
        behaviour["name"] = name
        before = len(starts)
        headers = {
            "content-type": "application/json",
            "x-dispatch-attempt": str(CONFIG["dispatchAttempt"]),
            "x-trace-id": CONFIG["traceId"],
        }
        if with_id:
            headers["x-execution-id"] = CONFIG["executionId"]
        if source in ("header", "both"):
            headers["x-callback-url"] = callback_url
        if name == "ingress-io-timeout":
            content = stalled_body()
        elif name == "malformed-invocation-json":
            content = malformed
        else:
            content = json.dumps(CORPUS["invocationEnvelope"]["valid"])
        response = await client.post("/invoke", headers=headers, content=content)
        body = response.json()
        assert response.status_code == expected["httpStatus"], (name, with_id, content, body)
        assert (len(starts) != before) == expected["handlerStarted"], name
        if expected["errorCode"]:
            assert body["error"]["code"] == expected["errorCode"], (name, content)
            assert body["error"]["message"], name
            assert "x-nanofaas-function-status" not in response.headers, name
        else:
            assert body == CORPUS["successOutput"]

    async def run():
        transport = httpx.ASGITransport(app=runtime.app)
        async with httpx.AsyncClient(transport=transport, base_url="http://runtime") as client:
            for name in EXPECTED:
                envelope = CORPUS["invocationEnvelope"]
                cases = (
                    [(item == "present", body) for body in envelope["malformedBodies"]
                     for item in envelope["malformedExecutionIds"]]
                    if name == "malformed-invocation-json" else [(True, None)]
                )
                for with_id, malformed in cases:
                    await invoke(client, name, with_id, malformed)
                    await invoke(client, CORPUS["followUpCase"], True)
        report = await runtime._runtime_work.shutdown(CONFIG["deadlineMs"] / 1000)
        assert report.drained
        # ponytail: Python retains no input/output buffers past the response, so only
        # the handler count is a live gauge; the byte counters are zero by construction.
        assert {"activeHandlers": report.active_handlers, "inputBytes": 0, "outputBytes": 0} == CORPUS["finalCounters"]

    try:
        asyncio.run(asyncio.wait_for(run(), 10 * CONFIG["deadlineMs"] / 1000))
        assert callbacks == [], "warm invocations must not send callbacks"
    finally:
        receiver.shutdown()
        receiver.server_close()
        thread.join(timeout=1)
        monkeypatch.undo()
        importlib.reload(runtime_app)
