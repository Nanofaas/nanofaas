# nanofaas JavaScript Function SDK

TypeScript-first SDK for authoring NanoFaaS functions on Node.js.

## Public API

```ts
import { createRuntime } from "nanofaas-function-sdk";

const runtime = createRuntime();
runtime.register("echo", async (_ctx, req) => req.input);
await runtime.start();
```

Handlers receive a request-scoped context with `executionId`, optional `traceId`,
structured logger methods, timeout `signal`, and `isColdStart`.

## Runtime contract

- `POST /invoke`
- `GET /health`
- `GET /metrics`

Inputs follow the NanoFaaS `InvocationRequest` shape:

```json
{
  "input": { "hello": "world" },
  "metadata": { "tenant": "demo" }
}
```

Runtime configuration comes from:

- `PORT`
- `EXECUTION_ID`
- `TRACE_ID`
- `FUNCTION_HANDLER`
- `NANOFAAS_HANDLER_TIMEOUT`

`createRuntime` also accepts finite positive ownership limits, so every retained
resource is finite:

- `maxConcurrentHandlers: 32`
- `maxInputBytes: 1 MiB`
- `maxOutputBytes: 1 MiB`
- `bodyReadTimeoutMs: 5000`
- `shutdownTimeoutMs: 5000`

When an option is omitted, the byte and handler limits read the same variables as
the other SDKs: `NANOFAAS_MAX_CONCURRENT_HANDLERS`, `NANOFAAS_MAX_INPUT_BYTES` and
`NANOFAAS_MAX_OUTPUT_BYTES`. An explicit option takes precedence.

Handler admission is fail-fast. Retryable handler saturation and stopping responses
include `Retry-After: 1`. The metrics endpoint exposes active handler and retained
input/output byte gauges. `maxOutputBytes` has a 102-byte minimum, so every canonical
error envelope fits; a smaller value is rejected when the runtime is created.

The result of a warm invocation travels only in the `/invoke` response: the runtime
never posts a completion callback, and `CALLBACK_URL` and `X-Callback-Url` are ignored.
The callback options and variables (`callbackUrl`, `callbackQueueSize`,
`maxCallbackPayloadBytes`, `maxPendingCallbackBytes`, `callbackAttemptTimeoutMs`,
`callbackMaxAttempts`, `NANOFAAS_MAX_PENDING_CALLBACKS`,
`NANOFAAS_MAX_CALLBACK_PAYLOAD_BYTES`, `NANOFAAS_MAX_PENDING_CALLBACK_BYTES`,
`NANOFAAS_CALLBACK_ATTEMPT_TIMEOUT`, `NANOFAAS_CALLBACK_MAX_ATTEMPTS`) and the
`runtime_callback_failures`, `runtime_pending_callbacks`,
`runtime_pending_callback_bytes` and `runtime_serialized_callback_bytes` metrics were
removed. A malformed JSON body gets `400 INVALID_JSON` before the handler starts, with or
without an execution ID; the ID is checked only once the body has been read. A body that is
empty, or JSON but not an object, is `400 INVALID_JSON` too, where it used to reach the
handler as raw input; an object without `input` now passes `null` instead of the whole object; and a `metadata` or `headers` that is not a string map is `INVALID_JSON` instead of
`INVALID_REQUEST`.

## Stopping

`start()` installs SIGTERM and SIGINT handlers: on either signal the runtime runs `stop()`
(new invocations get `503 RUNTIME_STOPPING`, running handlers settle
within `shutdownTimeoutMs`) and then exits with code 0. Without them, Node as a container's
PID 1 ignores SIGTERM, so every stop would wait for the orchestrator's timeout and end in
SIGKILL. `stop()` removes the handlers, and a second signal during the drain takes the default
action. Pass `handleSignals: false` to `createRuntime` when the runtime is embedded in an
application that handles process signals itself.

## Development

```bash
npm install
npm test
npm run build
```

The test command runs files serially so independent HTTP fixtures do not compete
with the 40–50 ms I/O deadlines. Tests still exercise concurrent invocations.
Fixtures establish HTTP readiness before timed lifecycle actions; setup and
assertion-only metric collection are outside the corpus lifecycle budget.

## Common logging contract

`NANOFAAS_LOG_FORMAT=json` enables the shared contract; default text is available and `NANOFAAS_LOG_SERVICE` selects the service name. JSON levels are uppercase, missing execution/trace IDs are omitted, and logger fields are now nested under `attributes`, preventing application values from overwriting runtime identity. Handler and callback contexts are isolated across async work. No process console methods or host logging configuration are replaced.
