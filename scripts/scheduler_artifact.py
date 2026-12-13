"""Check the real bootJar separately from the intentionally broader JUnit classpath."""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from io import BytesIO
import json
import socket
import subprocess
import tempfile
from threading import Thread
import time
from urllib.error import HTTPError
from urllib.request import Request, urlopen
from zipfile import ZipFile


def check_scheduler_artifact(root, enabled, with_sync=False):
    jar = root / "platform/control-plane/app/build/libs/app.jar"
    service = "it.unimib.datai.nanofaas.controlplane.service."
    with ZipFile(jar) as archive:
        entries = set(archive.namelist())
        scheduler_apis = [name for name in entries if name.startswith("BOOT-INF/lib/scheduler-api-")]
        engines = [name for name in entries
                   if name.startswith("BOOT-INF/lib/scheduler-") and name not in scheduler_apis]
        assert len(engines) == int(enabled), (jar, engines)
        assert len(scheduler_apis) == int(enabled), (jar, scheduler_apis)
        runtime_apis = [name for name in entries if name.startswith("BOOT-INF/lib/execution-runtime-api-")]
        assert len(runtime_apis) == 1, (jar, runtime_apis)
        contracts = {f"it/unimib/datai/nanofaas/executionruntimeapi/{name}.class" for name in (
            "SchedulerControl", "SchedulerSelection", "SchedulingIndex", "SchedulingStrategy", "SchedulingTicket"
        )}
        with ZipFile(BytesIO(archive.read(runtime_apis[0]))) as execution_api:
            assert contracts.isdisjoint(execution_api.namelist()), runtime_apis
        if enabled:
            with ZipFile(BytesIO(archive.read(scheduler_apis[0]))) as scheduler_api:
                assert contracts.issubset(scheduler_api.namelist()), scheduler_apis
            with ZipFile(BytesIO(archive.read(engines[0]))) as engine:
                assert contracts.isdisjoint(engine.namelist()), engines
                assert "it/unimib/datai/nanofaas/scheduler/SchedulerEngine.class" in engine.namelist(), engines
        imports = archive.read(
            "META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports"
        ).decode().splitlines()
        assert imports.count(service + "SchedulerConfiguration") == int(enabled), imports
        assert imports.count(service + "EngineSyncQueueConfiguration") == int(with_sync), imports
        package = "BOOT-INF/classes/" + service.replace(".", "/")
        for adapter in ("SchedulerConfiguration", "EngineInvocationEnqueuer",
                        "EngineAdmissionGateway", "EngineWorkloadMetricsSource",
                        "SchedulerLifecycleAdapter"):
            assert (package + adapter + ".class" in entries) == enabled, (jar, adapter)
        for adapter in ("EngineSyncQueueGateway", "EngineSyncQueueConfiguration"):
            assert (package + adapter + ".class" in entries) == with_sync, (jar, adapter)
        sync_libraries = [name for name in entries if name.startswith("BOOT-INF/lib/sync-queue-")]
        assert len(sync_libraries) == (2 if with_sync else 0), (jar, sync_libraries)
        assert not any(name.startswith("BOOT-INF/lib/sync-queue-spi-") for name in entries), jar
        assert package + "ExecutorBackedInvocationEnqueuer.class" in entries, jar
    print(f"{jar} bytes={jar.stat().st_size} scheduler={enabled}", flush=True)


def check_direct_runtime(root):
    """Run the actual direct-only product with a retryable upstream."""
    attempts = []

    class Upstream(BaseHTTPRequestHandler):
        def do_POST(self):
            self.rfile.read(int(self.headers.get("Content-Length", 0)))
            attempts.append(self.headers.get("X-Dispatch-Attempt"))
            success = self.path == "/recover" and len(attempts) == 2
            self.send_response(200 if success else 429)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(b'"ok"' if success else b'"busy"')

    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]

    def request(path, data=None):
        url = f"http://127.0.0.1:{port}/v1/functions{path}"
        body = json.dumps(data).encode() if data is not None else None
        try:
            with urlopen(Request(url, body, {"Content-Type": "application/json"}), timeout=30) as reply:
                return reply.status, reply.read()
        except HTTPError as error:
            return error.code, error.read()

    jar = (root / "platform/control-plane/app/build/libs/app.jar").resolve()
    with tempfile.TemporaryDirectory() as work, ThreadingHTTPServer(("127.0.0.1", 0), Upstream) as server:
        Thread(target=server.serve_forever, daemon=True).start()
        process = subprocess.Popen([
            "java", "-XX:ActiveProcessorCount=2", "-jar", str(jar), "--server.address=127.0.0.1",
            f"--server.port={port}", "--management.server.port=0",
            f"--nanofaas.registry.path={work}/functions.json", "--logging.level.root=WARN",
        ], cwd=work)
        try:
            deadline = time.monotonic() + 90
            while process.poll() is None and time.monotonic() < deadline:
                try:
                    if request("")[0] == 200:
                        break
                except OSError:
                    pass
                time.sleep(0.2)
            else:
                raise AssertionError(f"Direct-only server failed readiness, exit={process.poll()}")
            for name, retries in [("recover", 1), ("exhaust", 2)]:
                attempts.clear()
                response = request("", {
                    "name": name, "image": "fixture", "executionMode": "EXTERNAL",
                    "endpointUrl": f"http://127.0.0.1:{server.server_port}/{name}",
                    "timeoutMs": 15000, "concurrency": 1, "queueSize": 10, "maxRetries": retries,
                })
                assert response[0] in (200, 201), response
                rejected = request(f"/{name}:enqueue", {"input": {}})
                assert rejected[0] == 501 and not attempts, (rejected, attempts)
                result = request(f"/{name}:invoke", {"input": {}})
                assert result[0] == (200 if name == "recover" else 429), result
                assert attempts == [str(i + 1) for i in range(retries + 1)], (result, attempts)
                print(f"{name} status={result[0]} attempts={attempts}", flush=True)
        finally:
            process.terminate()
            try:
                process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()
            server.shutdown()
