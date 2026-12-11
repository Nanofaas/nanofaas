# nanofaas Watchdog

Lightweight Rust process supervisor for function containers. Supports multiple programming languages and execution modes.

## Supported Languages

| Language | Mode | Example |
|----------|------|---------|
| Java (Spring Boot) | HTTP | Server on port 8080 |
| Python (FastAPI/Flask) | HTTP | Server on port 8080 |
| Python (script) | STDIO | Read stdin, write stdout |
| Node.js (Express) | HTTP | Server on port 8080 |
| Node.js (script) | STDIO | Read stdin, write stdout |
| Bash/Shell | FILE | Read /tmp/input.json, write /tmp/output.json |
| Any binary | FILE or STDIO | Flexible |

## Execution Modes

### HTTP Mode (default)
For runtimes that expose an HTTP server.

```
Watchdog                          Function Runtime
    │                                    │
    ├── spawn process ──────────────────►│
    │                                    │
    ├── poll /health (max 10s) ────────►│
    │                              200 OK│
    │                                    │
    ├── POST /invoke {payload} ────────►│
    │                         {response}│
    │                                    │
    └── kill process ──────────────────►│
```

**Environment:**
```bash
EXECUTION_MODE=HTTP
WATCHDOG_CMD="java -jar /app/app.jar"
RUNTIME_URL=http://127.0.0.1:8080/invoke
HEALTH_URL=http://127.0.0.1:8080/health  # optional
```

### STDIO Mode
For simple scripts that read JSON from stdin and write JSON to stdout.

```
Watchdog                          Function Script
    │                                    │
    ├── spawn process ──────────────────►│
    │                                    │
    ├── write payload to stdin ─────────►│
    │   {"input": ...}                   │
    │                                    │
    │◄── read response from stdout ──────┤
    │   {"result": ...}                  │
    │                                    │
    └── (process exits)                  │
```

**Environment:**
```bash
EXECUTION_MODE=STDIO
WATCHDOG_CMD="python3 /app/handler.py"
```

### FILE Mode
For processes that prefer file-based I/O.

```
Watchdog                          Function Process
    │                                    │
    ├── write /tmp/input.json            │
    │                                    │
    ├── spawn process ──────────────────►│
    │                                    │
    │   (process reads INPUT_FILE)       │
    │   (process writes OUTPUT_FILE)     │
    │                                    │
    │◄── (process exits) ────────────────┤
    │                                    │
    └── read /tmp/output.json            │
```

**Environment:**
```bash
EXECUTION_MODE=FILE
WATCHDOG_CMD="/app/process.sh"
INPUT_FILE=/tmp/input.json
OUTPUT_FILE=/tmp/output.json
```

### Warm DEPLOYMENT Mode (`WARM=true`)
For long-running containers that handle multiple sequential invocations (OpenWhisk-style warm containers). The watchdog stays alive and processes invocations one at a time.

In this mode, the watchdog exposes an HTTP server and executes your handler per request (for `STDIO`/`FILE`), or proxies to an internal HTTP runtime (for `HTTP`).

**Environment:**
```bash
WARM=true
WARM_PORT=8080
EXECUTION_MODE=STDIO           # or: FILE | HTTP
WATCHDOG_CMD="/app/handler.sh" # command to run per invocation (STDIO/FILE) or internal runtime command (HTTP)
TIMEOUT_MS=30000
```

**Watchdog API (warm mode):**

| Endpoint | Method | Description |
|----------|--------|-------------|
| `/health` | GET | Health check, returns 200 OK |
| `/invoke` | POST | Invoke function |

**Invoke request (same as other nanoFaaS runtimes):**
- Header: `X-Execution-Id` (required)
- Header: `X-Trace-Id` (optional)
- Body: `InvocationRequest` JSON:
```json
{
  "input": {"any": "json"},
  "metadata": {"optional": "map"}
}
```

**Notes:**
- In warm DEPLOYMENT mode, the control plane reads the HTTP response body as the function output (no per-invocation callback). `CALLBACK_URL` is ignored there, and the control plane no longer sets it on warm containers; one-shot mode refuses to start without it.
- For `EXECUTION_MODE=HTTP`, configure `RUNTIME_URL`/`HEALTH_URL` to point to the internal runtime. By default the watchdog assumes the internal runtime listens on port `8081` in warm mode.
- The watchdog owns the internal HTTP runtime. If it exits unexpectedly, the watchdog exits with failure so the container platform can restart the container; it does not run an internal restart loop.
- `SIGTERM` and `SIGINT` trigger a graceful shutdown of the watchdog and its owned HTTP runtime.

## Examples

### Java (Spring Boot)

```dockerfile
FROM nanofaas/watchdog:latest AS watchdog
FROM eclipse-temurin:17-jre-alpine

COPY --from=watchdog /watchdog /usr/local/bin/watchdog
COPY app.jar /app/app.jar

ENV EXECUTION_MODE=HTTP
ENV WATCHDOG_CMD="java -jar /app/app.jar"
ENV RUNTIME_URL=http://127.0.0.1:8080/invoke

ENTRYPOINT ["/usr/local/bin/watchdog"]
```

### Python (FastAPI)

```dockerfile
FROM nanofaas/watchdog:latest AS watchdog
FROM python:3.12-slim

COPY --from=watchdog /watchdog /usr/local/bin/watchdog
COPY requirements.txt .
RUN pip install -r requirements.txt
COPY app.py /app/app.py

ENV EXECUTION_MODE=HTTP
ENV WATCHDOG_CMD="python3 -m uvicorn app:app --host 0.0.0.0 --port 8080"
ENV RUNTIME_URL=http://127.0.0.1:8080/invoke

ENTRYPOINT ["/usr/local/bin/watchdog"]
```

**app.py:**
```python
from fastapi import FastAPI

app = FastAPI()

@app.get("/health")
def health():
    return {"status": "ok"}

@app.post("/invoke")
def invoke(payload: dict):
    # Your function logic here
    return {"result": payload.get("input", "").upper()}
```

### Python (STDIO script)

```dockerfile
FROM nanofaas/watchdog:latest AS watchdog
FROM python:3.12-slim

COPY --from=watchdog /watchdog /usr/local/bin/watchdog
COPY handler.py /app/handler.py

ENV EXECUTION_MODE=STDIO
ENV WATCHDOG_CMD="python3 /app/handler.py"

ENTRYPOINT ["/usr/local/bin/watchdog"]
```

**handler.py:**
```python
#!/usr/bin/env python3
import json
import sys

# Read input from stdin
payload = json.load(sys.stdin)

# Your function logic
result = {"output": payload.get("input", "").upper()}

# Write output to stdout
json.dump(result, sys.stdout)
```

### Bash Script (FILE mode)

```dockerfile
FROM nanofaas/watchdog:latest AS watchdog
FROM alpine:3.24

COPY --from=watchdog /watchdog /usr/local/bin/watchdog
RUN apk add --no-cache jq bash
COPY handler.sh /app/handler.sh
RUN chmod +x /app/handler.sh

ENV EXECUTION_MODE=FILE
ENV WATCHDOG_CMD="/app/handler.sh"

ENTRYPOINT ["/usr/local/bin/watchdog"]
```

**handler.sh:**
```bash
#!/bin/bash

# Read input
INPUT=$(cat "$INPUT_FILE")

# Process (example: uppercase the input field)
RESULT=$(echo "$INPUT" | jq '{output: .input | ascii_upcase}')

# Write output
echo "$RESULT" > "$OUTPUT_FILE"
```

### Node.js (STDIO)

```dockerfile
FROM nanofaas/watchdog:latest AS watchdog
FROM node:24-alpine

COPY --from=watchdog /watchdog /usr/local/bin/watchdog
COPY handler.js /app/handler.js

ENV EXECUTION_MODE=STDIO
ENV WATCHDOG_CMD="node /app/handler.js"

ENTRYPOINT ["/usr/local/bin/watchdog"]
```

**handler.js:**
```javascript
let data = '';
process.stdin.on('data', chunk => data += chunk);
process.stdin.on('end', () => {
    const payload = JSON.parse(data);
    const result = { output: (payload.input || '').toUpperCase() };
    process.stdout.write(JSON.stringify(result));
});
```

## Environment Variables

| Variable | Required | Default | Description |
|----------|----------|---------|-------------|
| `WARM` | No | false | If true, watchdog starts an HTTP server and handles multiple invocations (warm DEPLOYMENT mode) |
| `EXECUTION_ID` | Yes (one-shot) | - | Unique execution identifier |
| `CALLBACK_URL` | Yes (one-shot) | - | Control plane callback URL |
| `EXECUTION_MODE` | No | HTTP | `HTTP`, `STDIO`, or `FILE` |
| `TIMEOUT_MS` | No | 30000 | Function timeout in milliseconds |
| `TRACE_ID` | No | - | Distributed tracing ID |
| `WATCHDOG_CMD` | No | `java -jar /app/app.jar` | Command to run |
| `RUNTIME_URL` | No | `http://127.0.0.1:8080/invoke` (one-shot) / `http://127.0.0.1:8081/invoke` (warm) | HTTP invoke endpoint (HTTP mode) |
| `HEALTH_URL` | No | derived from RUNTIME_URL | HTTP health endpoint |
| `READY_TIMEOUT_MS` | No | 10000 | Max startup wait time |
| `INPUT_FILE` | No | `/tmp/input.json` | Input file (FILE mode) |
| `OUTPUT_FILE` | No | `/tmp/output.json` | Output file (FILE mode) |
| `INVOCATION_PAYLOAD` | No | `null` | JSON payload (one-shot only) |
| `WARM_PORT` | No | 8080 | HTTP port for warm server (when `WARM=true`) |

## Lifecycle and validation

`WATCHDOG_CMD` is parsed as an argv-style command and preserves shell-style quoted arguments (for example, `python3 -c 'print("hello world")'`). It is not executed through a shell. Invalid quoting, unsupported `EXECUTION_MODE` values, and non-numeric `TIMEOUT_MS`, `READY_TIMEOUT_MS`, or `WARM_PORT` are configuration errors and cause startup to fail.

Every child starts in its own process group. On timeout or shutdown the watchdog sends `SIGTERM` to the group, waits briefly, then escalates to `SIGKILL` and reaps the child. This includes descendants started by the handler.

For one-shot invocations, delivering the callback is part of success: the watchdog retries delivery three times with backoff and exits non-zero if all attempts fail. Clients must therefore continue to treat callbacks as at-least-once delivery and remain idempotent.

## Callback Format

### Success
```json
{
  "success": true,
  "output": { "result": "value" },
  "error": null
}
```

### Error
```json
{
  "success": false,
  "output": null,
  "error": {
    "code": "TIMEOUT",
    "message": "Function exceeded timeout of 30000ms"
  }
}
```

## Error Codes

| Code | Description |
|------|-------------|
| `SPAWN_ERROR` | Failed to start the function process |
| `STARTUP_ERROR` | Runtime didn't become ready (HTTP mode) |
| `FUNCTION_ERROR` | Function returned an error |
| `TIMEOUT` | Function exceeded configured timeout |

## Build

```bash
# Development
cargo build

# Release (optimized for size)
cargo build --release

# Docker
docker build -t nanofaas/watchdog:latest .
```

## Binary Size

| Build | Size |
|-------|------|
| Debug | ~15 MB |
| Release | ~4 MB |
| Release + strip | ~2 MB |

Performance characteristics depend on the function runtime, image, host, and configured limits. Measure the complete deployment with a reproducible benchmark before using latency or memory figures for capacity planning.

### STDIO invocation deadline

`TIMEOUT_MS` bounds the complete STDIO exchange in warm and one-shot modes:
stdin delivery, process completion, and draining both output pipes. Input and
output run concurrently, so a handler can emit output before consuming a large
request. On timeout or I/O failure the watchdog kills the invocation's process
group and reaps the leader. Pipe reads are canceled with the exchange, including
when a descendant holds a pipe open after the leader exits. A warm invocation
releases its lock before the next request is admitted.
