# Java CLI coverage of the public OpenAPI contract

12 December 2026 · [main at 2c520f9fb](https://github.com/Nanofaas/nanofaas-control-plane-java/tree/2c520f9fbfeb8094b6b49baba9187331c0c73b70) · [Issue #367](https://github.com/Nanofaas/nanofaas-control-plane-java/issues/367)

> Historical baseline before the [coverage work](../plans/2026-12-12-cli-coverage.md). See the [current command reference](../recipes.md#commands-by-module) and [executable route check](../../scripts/verify-cli-api.py).

**The packaged Java CLI reaches 27 of 36 operations (75%) across three recipes.** All seven API modules contribute CLI code and tests. Nine operations lack a command, all in offload. Two reachable operations have confirmed limitations. See the [operation matrix](2026-12-12-openapi-cli.csv) for command arguments, recipe, overlays and evidence by route.

## Counting rules

Count each HTTP method and templated path once. The [core contract](../../openapi/core.yaml) and [module fragments](../../platform/modules) define 36 distinct pairs. Seven lack an operation ID, four in P2P and three in runtime configuration. The union of the OpenAPI files packaged in the admin and offload server JARs matches those 36 pairs.

A verified route means a packaged command sent the expected method and path under a gateway prefix and exited successfully on a representative JSON or empty success response. This does not certify every field, error code or deployment environment. Coverage is the union across recipes. The internal execution callback, the OpenAPI document itself and convenience commands without independent REST operations are outside the denominator.

| Declaration | Reached | Declared | Tested entry points |
| --- | ---: | ---: | --- |
| Core | 10 | 10 | Function management, replicas, invoke, enqueue and execution lookup |
| build-metadata | 1 | 1 | `build-metadata` |
| forecasting | 2 | 2 | `forecast trace get` and `replace` |
| offload | 1 | 10 | `offload status` |
| p2p-discovery | 9 | 9 | Information, state, peers, config and overrides |
| runtime-config | 4 | 4 | `control-plane config get` with and without namespace, `patch` and `validate` |

The core declares the enqueue path with a 501 fallback. Only the [async-queue overlay](../../platform/modules/async-queue/openapi.yaml) supplies 202 acceptance, verified using `cli-admin`. The [sync-queue overlay](../../platform/modules/sync-queue/openapi.yaml) adds rejection diagnostics to invoke. The [offload overlay](../../platform/modules/offload/openapi.yaml) adds response headers to the same operation. None adds a new method and path pair.

## Findings and suggested order

### 1. Align the public contract and Java runtime

On an isolated Java control plane from `cli-admin`, a registered LOCAL echo function returned the following results for direct HTTP probes.

| Request | POST :invoke | POST :enqueue |
| --- | ---: | ---: |
| JSON with input and string metadata | 200 | 202 |
| JSON with missing input | 400 | 400 |
| JSON with null input | 400 | 400 |
| Raw application/octet-stream bytes | 415 | 415 |

[InvocationController](https://github.com/Nanofaas/nanofaas-control-plane-java/blob/34007c278c4bb10e774b0c4b6588b4c6939f9676/platform/control-plane/src/main/java/it/unimib/datai/nanofaas/controlplane/api/InvocationController.java#L198) consumes JSON and requires a non-null input. The [specification](../../openapi/core.yaml#L873) omits input from required fields, lists null as an input type, and advertises raw binary requests on both routes. It also advertises raw binary responses for invoke. A synthetic HTTP 200 binary response produced CLI exit 1 and `Failed to parse JSON`. A JSON envelope with base64 data is a separate representation.

Decide whether raw bytes are a supported transport before changing the CLI. Align the specification, server and contract tests on input validation, 400, 415 and binary handling. Preserve the existing JSON envelope contract.

### 2. Address the two partial invocation commands

- [Invoke](../../clients/cli/src/main/java/it/unimib/datai/nanofaas/cli/commands/invoke/InvokeCommand.java) and [enqueue](../../platform/modules/async-queue/cli/src/main/java/it/unimib/datai/nanofaas/cli/commands/invoke/EnqueueCommand.java) wrap the entire JSON argument as input and send null metadata. Add a separate metadata option and test it with inline JSON and file input.
- With sync-queue enabled a synthetic 429 included the queue rejection reason and retry delay on stderr. Enqueue omitted the supplied Retry-After on 429. Expose available delays without implicit retries.
- With offload enabled the CLI omitted execution node, remote target and terminal execution ID supplied as HTTP headers on 200. It also omitted the remote target on 502. Consider opt-in diagnostics to preserve JSON stdout for scripts.

### 3. Complete the offload surface deliberately

[OffloadCommand](../../platform/modules/offload/cli/src/main/java/it/unimib/datai/nanofaas/cli/commands/offload/OffloadCommand.java) implements the status pilot in #367. The other nine operations below share the prefix `/v1/admin/offload/one-shot`.

| Method and suffix | Suggested handling |
| --- | --- |
| GET /epochs/{epoch}/events | First read-only addition. Support after and limit, including cursor boundaries. |
| PUT /config | Require the expected revision through If-Match. |
| PUT /profiles/{id} | Handle revision and content digest over the submitted bytes. |
| PUT /clock-health | Preserve measurement timestamps. |
| POST /drain-and-release | Document ownership and drain preconditions. |
| POST /epochs/{epoch}/prepare | Keep legacy v1 preparation separate from v2. |
| POST /sessions/{sessionId}/epochs/{epoch}/prepare | Negotiate the v2 epoch. |
| POST /sessions/{sessionId}/epochs/{epoch}/activate | Activate the negotiated v2 epoch. |
| POST /sessions/{sessionId}/start | Start the automatic session. |

Prioritize events. Decide which state-changing operations belong in the operator CLI and which should remain automation-only. Record that decision per operation instead of treating every absence as a defect in #367.

## Evidence and regression checks

The audit used the three 0.24.0 ZIPs with CLI sources matching the merged tree. A loopback HTTP recorder checked 27 positive route probes and four additional response scenarios. Capability checks received the matching API documents. Separate probes covered binary response handling and unavailable commands. Both core and offload rejected enqueue locally, and admin rejected offload status locally, all with exit 2 and zero HTTP requests.

The LOCAL echo tests additionally exercised registration, invoke, enqueue and result retrieval against a real Java server. No production service was contacted. The simulated success fixtures test routing and response handling only. The Rust CLI is outside this Java audit.

To rebuild the packages run the following from the repository root with Java 25.

```sh
for recipe in cli-core cli-admin cli-offload; do
  ./gradlew assembleRecipeCli -Precipe="recipes/$recipe.yaml"
done
python3 scripts/verify-recipe-cli.py
```

[The packaging check](../../scripts/verify-recipe-cli.py) verifies class membership and offline help. It does not enforce operation coverage. For a future regression check, compare the matrix keys with the composed OpenAPI documents. Require an explicit classification for new routes and test module overlays separately. The matrix contains example arguments with placeholder files and identifiers. Run mutation tests only against disposable fixtures.
