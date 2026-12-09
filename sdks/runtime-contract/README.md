# SDK runtime saturation and failure contracts

This contract applies to direct `POST /invoke` calls as well as control-plane dispatches. The
machine-readable cases are in `saturation-wire-corpus.json`; every SDK has a thin adapter test that
parses that one file. P16a freezes the policy and inventory. P16b implements all count/byte limits
and runs each case against every runtime; P17 owns Python physical-work tracking and P18 owns
Java-lite shutdown resources.

## Common wire policy

Admission is fail-fast. A runtime must reserve input, handler and callback count/byte capacity
before starting the handler or making an avoidable large serialized copy. A callback requested by
the invocation is part of admission: the runtime must not accept work and silently discard its
terminal callback. Callback saturation is `429 RUNTIME_CALLBACK_SATURATED`; handler admission
saturation is `429 RUNTIME_HANDLER_SATURATED`. Oversized ingress is
`413 RUNTIME_INPUT_TOO_LARGE`. Output discovered after handler execution is
`500 RUNTIME_OUTPUT_TOO_LARGE`: the handler did start, its oversized output is not retained,
and a bounded error callback is still required. A request accepted after stop begins is
`503 RUNTIME_STOPPING`; after listener closure, connection refusal is the equivalent observable
outcome. These errors use `{"error":{"code":"...","message":"..."}}`; retryable admission
errors include `Retry-After: 1`.

All waits are finite and configurable. `HANDLER_TIMEOUT` is an attempt-level `504`, not P01's
per-waiter `408`: it may produce an error callback and then follow the control plane's configured
retry policy. Across dispatch retries, `X-Execution-Id` stays stable and
`X-Dispatch-Attempt` increments for each new invocation attempt. Callback delivery retries echo
the current invocation's attempt unchanged. SDK runtimes never redispatch; the control plane owns
that decision and caller idempotency.

Every acquired count and byte reservation remains owned until the represented work and retained
payload are physically gone. Release is mandatory on success, error, cancellation and stop.
Timing out an HTTP waiter does not prove a non-cooperative handler stopped. Callback delivery
exhaustion occurs after the invoke response, so it has no second HTTP response; it must be visible
through a bounded-cardinality failure metric and structured log,
and must release callback count, bytes and serialized body. Health remains independent enough to
report while invoke admission is saturated.

A final HTTP 2xx completes callback delivery. A final redirect without a successful response
uses the configured retry budget. HTTP 4xx responses other than 408 and 429 end delivery after
one attempt and increment the same delivery-failure counter as retry exhaustion. If a
successful result exceeds the callback payload limit, the runtime returns
`500 RUNTIME_OUTPUT_TOO_LARGE` and uses the existing reservation to deliver a bounded error
callback. Configure a limit large enough for the platform error envelope.

Use an HTTP base URL without a query string or fragment. When the base ends in
`/<id>:complete`, the runtime replaces that final segment with the current execution's
completion path. JavaScript and Python also accept the legacy per-request
`X-Callback-Url` override. The portable deployment setting is `CALLBACK_URL`.

The corpus `deadlineMs` values are finite harness deadlines, not production defaults. Ordered
actions use named barriers; P16b/P17/P18 runtime harnesses must implement them with latches,
events, contexts or abort signals. Elapsed sleep is not ordering evidence.

## Runtime execution and failure coverage

The historical P16a inventory is preserved in [ADR 238](../../docs/architecture/adr-238-engine-boundaries.md#historical-p16a-inventory). Its parser-only descriptions are not statements about the current runtimes. The saturation adapters now execute production runtime paths, including the existing callback saturation and exhaustion scenarios.

`failure-wire-corpus.json` is a companion to saturation/v3. Its `contractDefinitions` specify
the failure lifecycles, and `config` supplies deadlines, callback attempts, the payload limit and
stable execution, dispatch and trace identities. `finalCounters` requires physical drain. The
same validator validates both documents. Adapters exercise the production invoke paths with
local callback servers. They check HTTP outcomes, callback bytes and identity, attempts,
failure metrics and physical resource release. The control plane remains the sole redispatch owner.

### Invocation envelope

A portable invocation sends one JSON object with the function argument in `input`. Optional
`metadata` and `headers` fields are objects with string values. A JSON `null` inside `input`
is distinct from a top-level `null`. The shared fixture sends the portable shape and verifies
that syntactically malformed JSON returns 400 before the handler runs. With a known execution
ID and a configured callback, Java Lite, JavaScript and Python use the callback reservation
obtained before parsing to deliver `INVALID_JSON`. Spring, Go and Rust report that rejection
through the HTTP response. Handling of other shapes varies by runtime. Send the portable
shape when the same producer targets more than one runtime.

| Runtime | Envelope failure | Callback rejection / I/O deadline | Ingress deadline |
| --- | --- | --- | --- |
| Java | Throwing output getter through InvokeController | Real JDK transport and CallbackDispatcher | Blocking servlet stream through RuntimePayloadLimitFilter; stream released |
| Java-lite | Throwing output getter through InvokeHandler | Real JDK transport and InvokeHandler on HttpServer | Real partial TCP upload through HttpServer; fixed-length/chunked regression coverage |
| Python | Unserializable HandlerResponse output | Real HTTP callback endpoint through runtime.invoke | Pending ASGI body stream |
| Go | Unserializable HandlerResponse output | Real HTTP callback endpoint through Runtime.Handler | Blocking request body through Runtime.Handler |
| JavaScript | Circular HandlerResponse output | Real HTTP callback endpoint through createRuntime | Partial TCP upload with no body completion |
| Rust | Invalid envelope status through production encoding rejection | Real HTTP callback endpoint through TestRuntime | Pending body through production router |

Rust's public envelope contains only serde_json::Value, so an arbitrary unserializable envelope output cannot be constructed. Its invalid-status case proves the real rejection/callback/drain path; existing typed-output serialization tests cover serialization outside an envelope. No production fault-injection API is introduced.

Known differences are explicit fixture data, validated and applied by the named adapter: Python and JavaScript classify output encoding exceptions as `RUNTIME_OUTPUT_TOO_LARGE`; Java-lite classifies its normalization exception as `HANDLER_ERROR`; JavaScript uses `RUNTIME_BODY_TIMEOUT` for ingress. These are preserved public behaviors, not claims of cross-runtime code equality. Reclassification requires a separate compatibility change.

Java-lite reads and parses on a bounded virtual reader thread. At the body deadline it flushes the canonical 408 response with `Connection: close`, then interrupts the reader to close the blocked JDK SocketChannel. The admission reservation remains held until that physical reader returns. Real TCP tests cover fixed-length and chunked uploads with empty, partial and complete JSON in unfinished HTTP bodies, repeated timeouts, closed connections and a healthy subsequent invocation. The shared failure adapter now executes the real TCP ingress case.

Run schema/mutation tests with `python -m pytest sdks/runtime-contract`; runtime tests run with each SDK's normal test command. Java and Java-lite use SharedFailureWireCorpusTest; Python test_failure_wire_corpus.py; Go TestSharedFailureWireCorpus; JavaScript runtime-failure-corpus.test.ts; Rust failure_corpus_tests. Resources without a corresponding SDK aggregate counter are checked through their owner (handler/callback reservations or closed ingress stream), not invented gauges.

Python callback attempts use asynchronous HTTPX streaming. The attempt deadline
includes callback-worker admission and the entire redirect chain. Response bodies
are discarded by closing the response; cancellation closes the transport before
releasing reserved capacity. Handler threads remain separately bounded.

### Deployment settings and observability

`NANOFAAS_BODY_READ_TIMEOUT` and `NANOFAAS_CALLBACK_ATTEMPT_TIMEOUT` accept milliseconds
across SDKs. The JVM SDKs also accept their established `_MS` names, which take precedence
over the portable environment names. JavaScript accepts either, with the portable name taking
precedence. Configure an explicit value when a deployment requires the same deadline across
runtimes. For Java Lite, the builder takes precedence over `PORT` and over
`NANOFAAS_SHUTDOWN_TIMEOUT_MS` (whose portable alias is `NANOFAAS_SHUTDOWN_TIMEOUT`).
The defaults are port 8080 and a shutdown budget of five seconds. JavaScript runtime options
take precedence over environment settings.

| Runtime | Callback delivery-failure metric |
| --- | --- |
| Java Spring and Java Lite | `runtime_callback_failures_total` |
| Go and Rust | `nanofaas_runtime_callback_drops_total` |
| JavaScript | `runtime_callback_failures` |
| Python | `runtime_callback_delivery_failures_total` |

Use each runtime's metric and labels when aggregating delivery failures. Handler selection
by name is available in Java Spring, Go, JavaScript and Rust. Java Lite and Python register
one handler per runtime. Python handlers can access envelope metadata through
`nanofaas.sdk.context.get_metadata()`. Java Lite resolves `X-Trace-Id` before `TRACE_ID`
for both the handler and the callback.

Rust exposes `/runtime/status` and `/runtime/executions/{executionId}` for qualified one-shot
execution. Runtimes without these endpoints cannot provide the occupancy proof required by
the Rust control plane. Extending that protocol requires tracking physical release per
execution and dispatch attempt, in addition to the aggregate counters verified here.

## Shared logging contract

Structured logging uses [logging schema v1](logging-schema.json) and a shared cross-language corpus. Each event is one UTF-8 JSON line with `schemaVersion`, UTC `timestamp`, uppercase `level`, `service`, `logger`, and `message`. Invocation fields `executionId`, `traceId`, `functionName`, and positive `attempt` are optional and omitted when unavailable. Application fields belong under `attributes`; they cannot overwrite runtime correlation.

`NANOFAAS_LOG_FORMAT=json|text` selects the application format (default text); `NANOFAAS_LOG_SERVICE` optionally selects its service name. SDK embedding does not automatically replace the host logger. Python JSON output migrates `execution_id`/`trace_id` to the canonical camelCase names. Modules in one process share its backend; independent executables configure their own logging. No runtime sends directly to the log backend.
