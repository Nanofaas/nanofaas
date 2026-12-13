# Module boundaries and repository layout

See the [migration and verification record](control-plane-verification.md) for package changes, commands and test results.

The platform separates host contracts, optional capabilities and shared implementation libraries. Selectable module IDs stay stable across source directory changes.

## Roles and names

| Location/name | Role and semantics |
| --- | --- |
| `platform/control-plane/app` | HTTP entry points, persistence, lifecycle and dispatch orchestration. |
| `platform/control-plane/core/services` | Pure registry and catalog logic in `:core-services`. |
| `platform/control-plane/core/deployment-api` | Shared `:deployment-provider-api` contracts. |
| `platform/libs/deployment/container-runtime` | Shared deployment backend runtime. |
| `platform/control-plane/core/api` (`:control-plane-api`) | Host extension contracts, workload observations and capacity control. |
| `shared/java/common`, `shared/java/logging-runtime` | Shared DTOs, handler contracts, support code and the structured-log encoder, used by the platform, SDKs and functions alike. |
| `platform/control-plane/core/execution-runtime` | Mandatory execution state and lifecycle. The nested `api/` provides `:execution-runtime-api`. Both projects are present in every server build. |
| `platform/libs/scheduler` | `:scheduler` owns the pending store, active index and worker lifecycle in `it.unimib.datai.nanofaas.scheduler`. Strategies compile against `:scheduler-api` in the nested `api/` directory. |
| `platform/modules/deployment-provider/` | Container directory of the deployment family (README only, no build file). The backends live in `k8s/`, `container/` and `containerd/` under their unchanged IDs. |
| `platform/modules/forecasting/api` (`:forecasting-api`), `platform/modules/p2p-discovery/api` (`:p2p-api`) | Consumer contracts for the named capabilities, inside the module that owns them. `api` denotes what consumers may reference. |
| `platform/modules/<capability>` | Optional implementations, identified by their descriptor ID. Queue, offload, forecasting and configuration names retain their semantics. |
| `sdks/<language>`, `services/<language>`, `functions/<language>` | SDKs, runnable services and function examples, with their existing execution semantics. |

Each selectable module has a `module.properties` descriptor and its own
`api/`, `cli/`, implementation and tests. The plugin resolves selected IDs
as `:control-plane-modules:<id>`. The host contracts and shared libraries
have no module descriptor.

Optional deployment implementations retain `*-deployment-provider` IDs. The `container-deployment-provider` module implements the `container-local` backend: a module ID and a public runtime backend identifier have different roles.

Gradle composition and recipe JSON Schemas belong to the external [nanofaas-gradle-plugin](https://github.com/Nanofaas/nanofaas-gradle-plugin) repository. NanoFaaS owns recipe packaging templates in `deploy/recipes/`, the shared native builder in `tools/native-java`, and checks of its real build files in `tools/build-tests`. `deploy/` owns operational configuration. `platform/control-plane/app/Dockerfile` packages a prebuilt JAR; `Dockerfile.from-source` compiles from the repository-root context. The source filename now identifies its build semantics, independently of Compose. Recipe Dockerfiles remain filesystem inputs and are not copied into application staging.

## Dependency boundaries

Production optional modules depend on contracts and shared libraries. Module integration tests can use the control plane, execution runtime and scheduler implementations. Sync queue owns its strategy, admission policy, wait estimator, settings and metrics. The app binds them to the shared engine when selected.

The contract map and its Gradle projects are listed in [the control-plane guide](../control-plane.md#what-a-module-compiles-against). The production graph check verifies descriptor requirements on sibling APIs and blocks implementation dependencies. Bytecode checks select classes by code source and enforce the API shape and allowed dependencies. The [testing guide](../testing.md#module-boundaries) describes the module and core-only profiles.

## Scheduling and verification

The host wires `:scheduler` and `:execution-runtime` independently. The engine
holds pending tickets while the runtime coordinates attempts and owns capacity.
Queue modules supply the ordering policies. Neither structural library can
depend on the other in production. Consumers that used the engine directly
must update its imports from `it.unimib.datai.nanofaas.execution` to
`it.unimib.datai.nanofaas.scheduler` and recompile. The public strategy
interfaces remain in `it.unimib.datai.nanofaas.executionruntimeapi`.

| Recipe | Available strategies | Scheduler suites |
| --- | --- | --- |
| `core` | None | Direct dispatch and retry without the engine or scheduler API |
| `async-only` | `per-function` | Base suites plus async module tests |
| `sync-only` | `shared-queue` | Base suites plus sync module tests |
| `queues` | Both, with runtime configuration | Base suites, both modules, conformance, model and switch races |

Run `./gradlew :scheduler:test :execution-runtime:test :verifyModuleContracts`
for the library and dependency checks. Use `python3 scripts/verify-java-selection.py queues`
or substitute a profile from the table to assemble a recipe with unselected
module sources removed. Server verification with a queue strategy requires a successful
`PendingWorkStoreTest` in the same invocation. CLI-only assembly remains independent.

Queue observation events now use the logger
`it.unimib.datai.nanofaas.scheduler.QueueObservation`, which defaults to OFF.
Update collectors before using [per-attempt queue measurements](../testing/one-shot-roulette.md).

### Scheduler verification on 13 December 2026

These results compare Java `438079349` with nanofaas-rust `3c5d827`.
Counts are successful cases in the named suites. Each row compares
behavior across implementations. The two test inventories differ.

| Behavior | Java | Rust |
| --- | --- | --- |
| P1. Reservations and indexes | `PendingWorkStoreTest` (16), `SchedulerConformanceTest` (62) | Scheduler crate, `pending_work` (20) and `pending_work_root_review` (1) for the store |
| P2. Switching with ready and delayed work | `SchedulerEngineSwitchTest` (19), `SchedulerSwitchRaceTest` (10) | Host library, `scheduler_switch_tests` (24) |
| P3. Wakeups, retries and completion | `SchedulerModelTest` (1), `CapacitySignalWakesTheEngineTest` (2) | Host library, `scheduler_worker_tests` (17) and the seeded attempt model (1) |
| P4. Composition and capability | `CoreOnlyApiTest` (2 in core), `SchedulerCompositionTest` (4) | Core `external_contract` (1), runtime-config with zero or one queue (1 per profile) |
| P5. HTTP switching and workload | `SchedulerSwitchHttpTest` (3), `SchedulerSwitchInvocationEquivalenceTest` (1), `EngineWorkloadMetricsTest` (3), two strategy independence cases | Both queues with runtime-config, five scheduler cases in `runtime_config` (10 total), `m3_async_queue` (25), `m3_sync_queue` (16) |

The host runs used both queues unless otherwise indicated. The two Java
core-only cases were skipped with queues enabled and passed in core.
The three Java suites using both real strategies are excluded when either
queue is absent. The Rust host library passed 513 cases and ignored one
environment-dependent TLS case. Latency requires a separate benchmark.
