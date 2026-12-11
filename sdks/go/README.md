# nanofaas Go Function SDK

Go SDK for authoring NanoFaaS functions with a warm-container HTTP runtime that mirrors the core behavior of the Java Spring SDK.

## Scope

- Persistent HTTP runtime for warm execution mode
- Cold-mode compatibility through environment fallback
- Request-scoped execution and trace context
- Built-in `/invoke`, `/health`, and `/metrics` endpoints
- Completion over the `/invoke` HTTP response only (no completion callbacks)

## Runtime model

In warm mode the function process stays alive and serves repeated requests on HTTP.
In cold mode the runtime can still resolve `EXECUTION_ID` and `TRACE_ID` from the environment when per-request headers are not present.
Handlers are expected to respect `context.Context` cancellation promptly. The runtime enforces request deadlines, but Go cannot forcibly terminate a handler goroutine that ignores cancellation.
Timed-out handler work therefore continues to own its handler slot and retained input until the goroutine physically returns. Invoke admission is fail-fast; health and metrics remain independent of invoke saturation.

## Environment variables

- `PORT`: HTTP listen port. Default `8080`.
- `EXECUTION_ID`: fallback execution identifier for cold mode.
- `TRACE_ID`: fallback trace identifier for cold mode.
- `FUNCTION_HANDLER`: optional handler name to select when multiple handlers are registered.
- `NANOFAAS_HANDLER_TIMEOUT`: handler wait timeout in milliseconds (or a Go duration). Default `30000`.
- `NANOFAAS_MAX_CONCURRENT_HANDLERS`: physical handler-work cap. Default `32`.
- `NANOFAAS_MAX_INPUT_BYTES`: maximum request body. Default `1048576`.
- `NANOFAAS_MAX_OUTPUT_BYTES`: maximum serialized response body. Default `1048576`.
- `NANOFAAS_BODY_READ_TIMEOUT`: request-body read timeout in milliseconds (or a Go duration). Default `5000`.
- `NANOFAAS_SHUTDOWN_TIMEOUT`: total stop/drain bound in milliseconds (or a Go duration). Default `5000`.

The result of a warm invocation travels only in the `/invoke` response. `CALLBACK_URL` and `X-Callback-Url` are ignored, and the callback settings above were removed (`NANOFAAS_MAX_PENDING_CALLBACKS`, `NANOFAAS_MAX_PENDING_CALLBACK_BYTES`, `NANOFAAS_MAX_CALLBACK_PAYLOAD_BYTES`, `NANOFAAS_CALLBACK_ATTEMPT_TIMEOUT`, `NANOFAAS_CALLBACK_MAX_ATTEMPTS`), together with the `nanofaas_runtime_callback_drops_total` metric and the `CallbackClient`, `CallbackDispatcher`, `InvocationResult`, `Success`, `Failure` and `SuccessWithEnvelope` APIs. A syntactically malformed body gets `400` with `error.code = "INVALID_JSON"` before the handler starts.

Values above production maxima fall back to their defaults before any allocation or timer is created. Maxima are 4,096 concurrent handlers, 64 MiB per input/output payload, one hour per handler, and five minutes for body reads and shutdown.

## Bounded JSON output contract

Before calling `encoding/json`, the runtime traverses handler values without creating a serialized copy. It rejects values whose conservative encoded upper bound exceeds the configured limit, cycles, excessive nesting, and unsupported encoders. Ordinary JSON-compatible Go values remain supported, including pointers, structs, maps with built-in keys, slices, arrays, `json.Number`, and `json.RawMessage`.

The runtime explicitly permits standard-library marshalers whose allocation bound is known and checked: `time.Time`, valid `net.IP`, and `net/netip` address, address-port, and prefix values. Nil pointers to these types remain JSON `null`. Invalid values still produce `OUTPUT_SERIALIZATION_ERROR`.

Migration note: arbitrary user-defined `json.Marshaler` and `encoding.TextMarshaler` implementations are rejected with `OUTPUT_SERIALIZATION_ERROR`, including value or pointer receiver methods on named nil slices/maps and addressable struct fields. Their methods return a newly allocated `[]byte`, so the runtime cannot enforce a pre-allocation size bound. Convert such outputs to ordinary bounded values or `json.RawMessage` produced under an application-owned limit. Variable-output standard types such as `math/big` and `regexp.Regexp` are not allowlisted.

## Planned public API

```go
package main

import (
	"context"
	"log/slog"

	"github.com/miciav/nanofaas/function-sdk-go/nanofaas"
)

func main() {
	rt := nanofaas.NewRuntime()
	rt.Register("echo", func(ctx context.Context, req nanofaas.InvocationRequest) (any, error) {
		nanofaas.Logger(ctx, slog.Default()).Info("handling request")
		return map[string]any{"echo": req.Input}, nil
	})

	if err := rt.Start(context.Background()); err != nil {
		panic(err)
	}
}
```

## Development

```bash
cd function-sdk-go
go mod tidy
go test ./...
```

### Function response headers and runtime failures

A `HandlerResponse` publishes its allowed headers, status and encoding marker
only after the runtime has serialized the output within its byte limit.
Serialization errors and oversized output return runtime errors without the
function-result marker or handler headers. A valid function response may still use a non-2xx status:
its marker lets the control plane distinguish it from a dispatch failure.

## Structured logging

Set `NANOFAAS_LOG_FORMAT=json` to use the shared JSON contract in runtime-owned logs; `NANOFAAS_LOG_SERVICE` overrides the service name. Custom `WithLogger` configuration takes precedence. Applications can create their own logger with `nanofaas.NewLogger(os.Stderr, "my-service")` and derive invocation identity with `nanofaas.Logger(ctx, base)`. Application attributes are nested under `attributes` and cannot replace canonical identifiers. No global slog logger is installed. The default runtime uses the host slog logger; explicitly configured text output remains available.
