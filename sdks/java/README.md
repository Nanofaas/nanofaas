# function-sdk-java

Spring Boot SDK for Nanofaas function containers.

This module lets a function author write a normal Spring Boot application and mark exactly one
handler bean with `@NanofaasFunction`. The runtime is auto-configured into the same application
context, so the control plane can invoke the function over HTTP without the author wiring the
request pipeline by hand.

## What this SDK solves

The SDK packages the runtime responsibilities that every function container needs:

- discover the handler bean from the Spring context
- read execution metadata from headers or environment variables
- execute the handler with a timeout boundary
- return the result, status and allowed headers in the HTTP response
- expose `/health` and `/metrics` for probes and scraping

The request lifecycle starts when the control plane calls `POST /invoke` and ends with the HTTP
response. The runtime never posts a completion callback: `CALLBACK_URL` and `X-Callback-Url` are
ignored. A body that is not a JSON invocation envelope gets `400` with
`error.code = "INVALID_JSON"` before the handler starts, with or without an execution ID.

Migration from the callback runtime:
- The SDK no longer defines a `RestClient` bean (nor `nanofaasCallbackHttpClient`). A function
  that injected `RestClient` now fails at startup with "No qualifying bean of type RestClient":
  inject Spring Boot's `RestClient.Builder` and call `build()`, or define its own bean.
- `CallbackClient`, `CallbackDispatcher`, `CallbackPayload` and `CallbackSaturatedException` were
  removed; the `InvokeController` constructors no longer take a `CallbackDispatcher` or a
  `JsonOutputNormalizer`; `RuntimeSettings` lost its `callbackUrl` component.
- The settings `nanofaas.callback.attempt.timeout-ms`, `max-attempts`, `max-payload-bytes`,
  `max-pending`, `max-pending-bytes` and `worker-count`, and the variables
  `NANOFAAS_CALLBACK_ATTEMPT_TIMEOUT(_MS)`, `NANOFAAS_CALLBACK_MAX_ATTEMPTS` and
  `NANOFAAS_MAX_CALLBACK_PAYLOAD_BYTES`, have no effect.
- The metrics `runtime_callback_failures`, `runtime_pending_callbacks` and
  `runtime_pending_callback_bytes` are gone: remove them from dashboards and alerts.

## Minimal usage

```java
package com.example.functions;

import it.unimib.datai.nanofaas.common.model.InvocationRequest;
import it.unimib.datai.nanofaas.common.runtime.FunctionHandler;
import it.unimib.datai.nanofaas.sdk.NanofaasFunction;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ExampleFunctionApplication {

    public static void main(String[] args) {
        SpringApplication.run(ExampleFunctionApplication.class, args);
    }
}

@NanofaasFunction
class HelloHandler implements FunctionHandler {

    @Override
    public Object handle(InvocationRequest request) {
        return "hello from nanofaas";
    }
}
```

The application class starts the Spring container. `@NanofaasFunction` makes the handler discoverable
as a bean so the runtime can resolve it at invoke time.

## Runtime contract

At request time the runtime expects these inputs:

- `X-Execution-Id` header or `EXECUTION_ID` environment variable
- `X-Trace-Id` header or `TRACE_ID` environment variable
- `FUNCTION_HANDLER` environment variable when more than one handler bean exists

In warm mode, the control plane can provide execution and trace identifiers per request through
headers. In one-shot mode, the same identifiers must already exist in the environment before the
Spring context starts.

The public endpoints exposed by the runtime are:

- `POST /invoke` to execute the active handler
- `GET /health` for runtime checks and watchdogs
- `GET /metrics` for Prometheus scraping

The control plane reads the result from the `/invoke` response. If that response is lost, the
control plane's retry policy may run the handler again for the same execution.

## Lifecycle boundaries

The runtime state is container-scoped:

- handler discovery happens during Spring bean initialization
- trace and execution IDs live in request-scoped MDC entries
- cold-start metadata is captured on the first request arrival

That means the SDK assumes a Spring Boot container that stays alive for multiple invocations in warm
mode, while still working with identifiers injected up front through the environment.

## Structured logging

Set `NANOFAAS_LOG_FORMAT=json` to emit the shared [logging contract](../runtime-contract/logging-schema.json); `NANOFAAS_LOG_SERVICE` selects the service name. Default text logging remains available. Invocation IDs are scoped across handler threads. Spring hosts may retain their own `logging.config`; an explicit host configuration takes precedence. The shared configuration can also be selected with `LOGGING_CONFIG=classpath:nanofaas-logback.xml`. No SDK sends logs directly to Loki.
