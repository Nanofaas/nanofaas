
## Structured logging

Set `NANOFAAS_LOG_FORMAT=json` to emit the shared [logging contract](../runtime-contract/logging-schema.json); `NANOFAAS_LOG_SERVICE` selects the service name. Default text logging remains available. Invocation IDs are scoped across handler threads. Spring hosts may retain their own `logging.config`; an explicit host configuration takes precedence. The shared configuration can also be selected with `LOGGING_CONFIG=classpath:nanofaas-logback.xml`. No SDK sends logs directly to Loki.

## Completion

The runtime answers `POST /invoke` only in the HTTP response and never posts a completion
callback: `CALLBACK_URL` and `X-Callback-Url` are ignored. A body that is not a JSON invocation
envelope gets `400 INVALID_JSON` before the handler starts, with or without an execution ID.

Migration from the callback runtime: `NANOFAAS_MAX_PENDING_CALLBACKS`,
`NANOFAAS_MAX_PENDING_CALLBACK_BYTES`, `NANOFAAS_MAX_CALLBACK_PAYLOAD_BYTES`,
`NANOFAAS_CALLBACK_ATTEMPT_TIMEOUT(_MS)`, `NANOFAAS_CALLBACK_MAX_ATTEMPTS`,
`NANOFAAS_CALLBACK_QUEUE_CAPACITY`, `NANOFAAS_CALLBACK_WORKER_COUNT` and the matching
`nanofaas.callback.*` system properties have no effect, and the `runtime_callback_failures`
metric is gone.
