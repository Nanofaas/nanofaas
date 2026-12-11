# nanofaas Python SDK

SDK for developing and running Python functions on the nanoFaaS platform.

## Features

- **Context Management**: Automatic propagation of `execution_id` and `trace_id`.
- **Structured Logging**: Built-in JSON logging compatible with nanoFaaS observability.
- **FastAPI Runtime**: High-performance HTTP runtime for one-shot and warm execution.
- **Async Support**: Native support for `async def` handlers.

## Usage

### 1. Create a Handler

```python
from nanofaas.sdk import nanofaas_function, context

logger = context.get_logger(__name__)

@nanofaas_function
def handle(input_data):
    exec_id = context.get_execution_id()
    logger.info(f"Processing execution {exec_id}")
    
    return {"echo": input_data}
```

### 2. Configuration

| Environment Variable | Description |
|----------------------|-------------|
| `HANDLER_MODULE` | Python module containing the decorated function |
| `EXECUTION_ID` | Default execution ID for one-shot mode |
| `NANOFAAS_HANDLER_TIMEOUT` | Handler wait timeout in milliseconds (default `30000`) |
| `NANOFAAS_MAX_CONCURRENT_HANDLERS` | Maximum physically active handlers (default `32`) |
| `NANOFAAS_MAX_INPUT_BYTES` | Invocation request-body cap (default `1048576`) |
| `NANOFAAS_MAX_OUTPUT_BYTES` | Handler output cap (default `1048576`) |
| `NANOFAAS_BODY_READ_TIMEOUT` | Request-body read timeout in milliseconds (default `5000`) |
| `NANOFAAS_SHUTDOWN_TIMEOUT` | Physical drain deadline in milliseconds (default `5000`) |

All count and byte limits must be positive integers. Timeouts must be finite and positive.

The result of a warm invocation travels only in the `/invoke` response: the runtime
never posts a completion callback, and `CALLBACK_URL` and `X-Callback-Url` are ignored.
`NANOFAAS_CALLBACK_WORKERS`, `NANOFAAS_MAX_PENDING_CALLBACKS`,
`NANOFAAS_MAX_CALLBACK_PAYLOAD_BYTES`, `NANOFAAS_MAX_PENDING_CALLBACK_BYTES`,
`NANOFAAS_CALLBACK_ATTEMPT_TIMEOUT`, `NANOFAAS_CALLBACK_MAX_ATTEMPTS` and the
`runtime_pending_callbacks`, `runtime_pending_callback_bytes`,
`runtime_active_callback_workers` and `runtime_callback_delivery_failures_total` metrics
were removed, and `httpx` is no longer a runtime dependency. A malformed JSON body gets
`400 INVALID_JSON` before the handler starts, with or without an execution ID; the ID is
checked only once the body has been read. A body that is JSON but not an object, or whose
`metadata` or `headers` is not an object, is `400 INVALID_JSON` too; it used to reach the
handler as raw input. A stopping runtime answers `503 RUNTIME_STOPPING`
even when its handler slots are full.

### 3. Local Development

Install dependencies:
```bash
uv pip install nanofaas-sdk
```

Run the runtime:
```bash
HANDLER_MODULE=my_handler uv run -m uvicorn nanofaas.runtime.app:app --port 8080
```

## Documentation

All SDK modules include comprehensive pydoc-compatible docstrings with parameter descriptions, return types, and usage examples. Access documentation via `pydoc`:

### Core SDK Modules

```bash
# Handler decorator and registration
python -m pydoc nanofaas.sdk.decorator

# Execution context (execution ID, trace ID, logger)
python -m pydoc nanofaas.sdk.context

# Structured JSON logging configuration
python -m pydoc nanofaas.sdk.logging

# FastAPI runtime server and endpoints
python -m pydoc nanofaas.runtime.app
```

### Examples

View the `nanofaas_function` decorator documentation:
```bash
python -m pydoc nanofaas.sdk.decorator.nanofaas_function
```

View context management functions:
```bash
python -m pydoc nanofaas.sdk.context.get_execution_id
python -m pydoc nanofaas.sdk.context.set_context
```

Documentation is also available in IDEs (VS Code, PyCharm) via docstring tooltips and autocomplete hints.

## Testing

Run tests with `uv`:
```bash
uv run --extra test pytest tests/
```

## Common logging contract

`NANOFAAS_LOG_FORMAT=json` selects canonical JSON at standalone startup when the process has no host logging handlers. Embedded applications retain their logger configuration; explicitly call `configure_logging(format="json")` or attach `JsonFormatter` to a handler you own. `NANOFAAS_LOG_SERVICE` defaults to `function-runtime`. JSON fields `execution_id` and `trace_id` are now `executionId` and `traceId`; missing IDs are omitted. Additional application fields use `extra={"attributes": {...}}`. Default configured format is text. Runtime identity and headers are restored after invocation and remain isolated in async/thread handler work.
