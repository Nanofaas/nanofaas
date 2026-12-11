# Module boundaries and repository layout

The platform separates host contracts, optional capabilities and shared implementation libraries. Selectable module IDs stay stable across source directory changes.

## Roles and names

| Location/name | Role and semantics |
| --- | --- |
| `platform/control-plane` | Application composition: HTTP entrypoints, lifecycle and dispatch orchestration. |
| `platform/control-plane/api` (`:control-plane-api`) | Host extension contracts, workload observations and capacity control. |
| `shared/java/common`, `shared/java/logging-runtime` | Shared DTOs, handler contracts, support code and the structured-log encoder, used by the platform, SDKs and functions alike. |
| `platform/modules/execution-runtime` | Mandatory execution state and lifecycle implementation. A structural project: it sits beside the modules but has no descriptor and is always composed, also with `none`. |
| `platform/modules/deployment-provider/` | Container directory of the deployment family (README only, no build file). The backends live in `k8s/`, `container/` and `containerd/` under their unchanged IDs; `container-runtime/` (`:container-deployment-runtime`) is their shared managed-container implementation. |
| `platform/modules/forecasting/api` (`:forecasting-api`), `platform/modules/p2p-discovery/api` (`:p2p-api`) | Consumer contracts for the named capabilities, inside the module that owns them. `api` denotes what consumers may reference. |
| `platform/modules/<capability>` | Optional implementations, identified by their descriptor ID. Queue, offload, forecasting and configuration names retain their semantics. |
| `sdks/<language>`, `services/<language>`, `functions/<language>` | SDKs, runnable services and function examples, with their existing execution semantics. |

Three kinds of project live under `platform/modules`. A **selectable module** has a `module.properties` beside its build file; the plugin discovers it at any depth and includes it as `:control-plane-modules:<id>`, whatever its directory name. A **structural project** (`execution-runtime`, `container-runtime`) has a build file and no descriptor; `settings.gradle` includes it under its own name and it is never selected. An **API project** (`<module>/api/`) is the contract of the component that contains it; `settings.gradle` includes it too, and discovery never descends into it.

Shared implementations retain `runtime` names; they are not presented as interface libraries. Optional deployment implementations retain `*-deployment-provider` IDs. The `container-deployment-provider` module implements the `container-local` backend: a module ID and a public runtime backend identifier have different roles. No package or public identifier is renamed for directory consistency.

Gradle composition and recipe JSON Schemas belong to the external [nanofaas-gradle-plugin](https://github.com/Nanofaas/nanofaas-gradle-plugin) repository. NanoFaaS owns recipe packaging templates in `deploy/recipes/`, the shared native builder in `tools/native-java`, and checks of its real build files in `tools/build-tests`. `deploy/` owns operational configuration. `platform/control-plane/Dockerfile` packages a prebuilt JAR; `Dockerfile.from-source` compiles from the repository-root context. The source filename now identifies its build semantics, independently of Compose. Recipe Dockerfiles remain filesystem inputs and are not copied into application staging.

## Dependency boundaries

Production optional modules depend on contracts and shared libraries. Core and execution runtime implementations are available to module integration tests. Sync queue contributes a scheduling strategy, settings and metrics; the core wires admission and the gateway against the mandatory engine.

The contract map and its Gradle projects are listed in [the control-plane guide](../control-plane.md#what-a-module-compiles-against). The production graph check verifies descriptor requirements on sibling APIs and blocks implementation dependencies. Bytecode checks select classes by code source and enforce the API shape and allowed dependencies. The [testing guide](../testing.md#module-boundaries) describes the module and core-only profiles.
