# Control-plane operation

The optional `p2p-discovery` module exchanges registered functions, backend image
inventories and scoped resource observations with direct active neighbors.
Its three sharing flags are independently mutable through `PATCH /v1/admin/p2p/config`;
inspection is available at `/v1/admin/p2p/information` and
`/v1/admin/p2p/peers/{id}/information` when both P2P and its admin API are enabled.
See [the module guide](../platform/modules/p2p-discovery/README.md#node-information)
for defaults, freshness, units, deployment variables and optional Kubernetes node-inventory RBAC.

The Java control plane is built directly with Gradle. Kubernetes deployments
use Helm:

```bash
./gradlew :control-plane:bootJar
helm upgrade --install nanofaas deploy/helm/nanofaas
```

The nanolab tool coordinates validation and experiments without owning task
implementations. Scenarios under `packages/nanolab/scenarios-v2` (in the nanolab
checkout) compose tasks from `workflow-tasks`; environment files bind host,
stack, and load-generator roles.

```bash
export NANOFAAS_ROOT="$(pwd)"
cd ../nanolab
./nanolab.sh inspect packages/nanolab/scenarios-v2/deployment-lifecycle-k8s.yaml
./nanolab.sh plan packages/nanolab/scenarios-v2/deployment-lifecycle-k8s.yaml \
  --environment packages/nanolab/environments/multipass.yaml
./nanolab.sh run packages/nanolab/scenarios-v2/deployment-lifecycle-k8s.yaml \
  --environment packages/nanolab/environments/external.yaml.example
```

Remote commands run through SSH and assume the repository at `<home>/nanofaas`.
VM provisioning remains an explicit Ansible/provider concern.

## Control-plane modules

The control plane has a minimal core and optional modules under
`platform/modules`. Each module publishes its entry-point configuration through
Spring Boot's `AutoConfiguration.imports` convention.

Select modules at build time with Gradle:

```bash
./gradlew :control-plane:bootJar -PcontrolPlaneModules=none
./gradlew :control-plane:bootJar -PcontrolPlaneModules=async-queue
./gradlew :control-plane:bootJar -PcontrolPlaneModules=sync-queue,runtime-config
./gradlew :control-plane:bootJar -PcontrolPlaneModules=all
./gradlew :control-plane:bootJar -PcontrolPlaneModules=k8s-deployment-provider
./gradlew :control-plane:bootJar -PcontrolPlaneModules=container-deployment-provider
./gradlew :control-plane:bootJar -PcontrolPlaneModules=containerd-deployment-provider \
  -PcontainerdMavenLocal=true -Dmaven.repo.local="$PWD/.gradle/containerd-m2"
# Invalid: the deployment providers are mutually exclusive.
./gradlew :control-plane:bootJar -PcontrolPlaneModules=k8s-deployment-provider,container-deployment-provider
```

The settings plugin `io.github.nanofaas.build` discovers
the Gradle projects under `platform/modules` that carry a `module.properties`
descriptor, at any depth, and validates selection before any task runs. A module
is selected by its descriptor ID, not by its directory: the Kubernetes backend in
`platform/modules/deployment-provider/k8s` is `k8s-deployment-provider`. The application lives in
`platform/control-plane/app`. Its mandatory projects live in
`platform/control-plane/core`. Queue strategies bring in the shared scheduler
from `platform/libs/scheduler`. The three deployment backends share
`platform/libs/deployment/container-runtime`.

### What a module compiles against

Each selectable module has a Gradle API project in its own `api/` directory.
The three provider APIs re-export `platform/control-plane/core/deployment-api`.
The core and the mandatory execution runtime also have their own API projects.

| Owner | Gradle API | Main contracts |
| --- | --- | --- |
| Control plane | `:control-plane-api` | Catalog, registration hooks, replica control, capacity, invocation routing and workload observations |
| Execution runtime | `:execution-runtime-api` | Attempt and generation identifiers, shared work, retries and completion ownership |
| Scheduler | `:scheduler-api` | Queue ordering strategies, scheduling index and tickets |
| Kubernetes, container and containerd | `:deployment-provider-api` | Deployment, targets, reservations, image inventory and validation |
| Async queue | `:async-queue-api` | Reserved. Its strategy implements the scheduler contract. |
| Sync queue | `:sync-queue-api` | Admission, configuration, depth and admission metrics callbacks |
| Autoscaler | `:autoscaler-api` | Latest scaling decision per function |
| Concurrency control | `:concurrency-control-api` | Per-replica in-flight target |
| Forecasting | `:forecasting-api` | Forecast queries and arrival observations |
| WASM forecasting | `:forecasting-wasm-api` | Reserved. Its algorithm implements the forecasting contract. |
| Build metadata | `:build-metadata-api` | Build and runtime identity |
| Offload | `:offload-api` | Reactive forwarding gateway and transport errors |
| P2P discovery | `:p2p-api` | Peer identity and application transport |
| Runtime config | `:runtime-config-api` | Namespaced snapshots, preparation and application of updates |

A callback in an API is an in-process extension point whose owner defines what a
consumer or implementation supplies. The Gradle classpath makes the contract
available at compile time. The module descriptor and build selection determine
which implementations Spring can activate. Core-only builds use the mandatory
execution runtime and the core's fallback implementations. The production graph
and API bytecode are checked by `verifyModuleContracts` and
`ModuleContractPurityTest`.

### What a profile without a managed provider does not build

Managed deployment orchestration exists exactly when a managed deployment provider bean does,
which happens only when a provider module is selected. An EXTERNAL control plane therefore
builds no replica-refresh pools, no wake-up executor, no wake-up timeout scheduler and no wake-up
gate: none of them could ever have a provider to call, so each would be threads idling for the
process's lifetime. The function catalog is unaffected, and the deployment coordinator is still
available — built on a replica snapshot that owns no pool, so a replica reading in that profile is
reported as unavailable rather than as zero replicas.

The dispatch path asks a `DeploymentReadiness` port before a DEPLOYMENT attempt. With a provider
that port is the wake-up gate; without one it is an immediate implementation, and the path
dispatches directly rather than through the wake-up wrapper.

Where a module needs something a contract cannot express — the function catalog, replica
control, wake-up state, offload counters, hot admission limits — it consumes a narrow port
(`FunctionCatalogView`, `ManagedReplicaControl`, `DeploymentWakeUpControl`, `OffloadMeters`,
`AdmissionLimitsControl`) that the core implements. Each carries only the operations its
consumers use, so a control loop that reads the catalog cannot mutate it, and an offload
gateway that counts attempts cannot register meters.
The equivalent environment selector is `NANOFAAS_CONTROL_PLANE_MODULES`;
the project property `-PcontrolPlaneModules=...` has precedence. `none` cannot
be combined with other values. `all` selects every compatible module, preferring
`defaultEnabled=true` when a default and a non-default module conflict; conflicts
between modules with equal `defaultEnabled` values are ambiguous and fail the
build. Unknown names and other constraint violations also fail the build. The
default selects only descriptors whose `defaultEnabled=true`: every module
except `container-deployment-provider`, `containerd-deployment-provider`,
`forecasting-wasm` and `p2p-discovery`.
With `-Precipe=<file>`, a [distribution recipe](recipes.md)'s
`controlPlane.modules` is the only selection source: `-PcontrolPlaneModules` is
rejected and the environment selector is ignored.

The three managed providers (`k8s-deployment-provider`,
`container-deployment-provider`, `containerd-deployment-provider`) are pairwise
exclusive. Kubernetes is default-enabled, so `all` selects it and excludes the
two local providers. Select the Docker or rootless containerd provider explicitly
for that backend; selecting any pair explicitly fails the build. The containerd
provider needs the pinned source snapshots described in
[rootless containerd deployment](deployment-containerd.md).

Each descriptor uses this format:

```properties
schemaVersion=1
id=sync-queue
defaultEnabled=false
requires.strong=
requires.weak=runtime-config
conflicts=async-queue
```

`requires.strong` must be selected (including transitively), while
`requires.weak` is optional. `conflicts` rejects a selected incompatible pair.
Selections are exposed to project builds as the immutable sorted Gradle extra
property `nanofaasSelectedControlPlaneModules`.

Every invocation uses the descriptor defaults unless a selector is supplied;
module selection is resolved at settings configuration time and cannot vary
within one build.

Current modules:

- `async-queue` — per-function scheduling strategy for the composed engine
- `sync-queue` — shared-queue scheduling strategy + sync admission/backpressure
- `async-queue` and `sync-queue` may both be selected: each contributes a
  `SchedulingStrategy` to one shared `SchedulerEngine` (issue #208's manual
  scheduler switching), not a separate worker; with both present the active
  strategy is chosen at startup (`nanofaas.scheduler.strategy`, defaulting to
  `per-function`) and can be hot-switched afterwards through
  `/v1/admin/runtime-config/scheduler` — see "Workload metrics" below
- `autoscaler` — internal replica scaler and scaling metrics integration
- `concurrency-control` — per-function concurrency governor (`FIXED`,
  `STATIC_PER_POD`, `ADAPTIVE_PER_POD`, `BUDGETED`, `SOJOURN`); **requires
  one of `async-queue` or `sync-queue`, and `forecasting`**, whose Holt update
  SOJOURN uses
- `runtime-config` — hot runtime config service and namespaced admin API; modules
  contribute their editable parameters through the runtime-config extension SPI
- `build-metadata` — `/modules/build-metadata` diagnostics endpoint
- `k8s-deployment-provider` — default-enabled Kubernetes managed deployment
  backend; mutually exclusive with both local providers
- `container-deployment-provider` — local Docker-compatible deployment backend;
  mutually exclusive with the other managed providers
- `containerd-deployment-provider` — rootless containerd/crun/CNI backend;
  mutually exclusive with the other managed providers
- `offload` — conditional transparent proxy of sync invocations to a remote
  instance
- `forecasting` — per-function external arrival-rate forecasts (EWMA, Holt, ARI
  or an uploaded oracle trace), switchable through the runtime-config
  `forecasting` namespace; default-enabled and inert unless enabled, except for
  the shared `HoltUpdate` bean — see [forecasting](forecasting.md)
- `p2p-discovery` — node discovery, latency measurement, neighbour selection
  and messaging between NanoFaaS nodes; primitives only, invocations are not
  routed through it — see `platform/modules/p2p-discovery/README.md`

### Modules that need other modules

`concurrency-control` consumes two contracts published once by the composed
engine: `WorkloadMetricsSource` for queue depth and in-flight observations, and
`WorkloadCapacityController` for publishing the computed limits that enforce
concurrency. The module declares `requires.oneOf=async-queue,sync-queue`, so
at least one strategy module must be selected; it **refuses to start** when
neither is present (silently — no bean satisfies its
`@ConditionalOnBean(WorkloadMetricsSource.class)` — which is why the context
tests for both queue modules assert this bean's presence directly).

`autoscaler` requires one of `async-queue` or `sync-queue`; its workload metrics
source is the same single, engine-backed bean. The Gradle module selector
rejects an autoscaler selection without a queue provider.

### Workload metrics

Whichever strategy module(s) are selected, `SchedulerConfiguration` publishes
exactly one `WorkloadMetricsSource` (`EngineWorkloadMetricsSource`, backed by
the engine's own per-function reservation counters and `DispatchCapacity`'s
per-function state — never a backlog scan) and binds it through
`WorkloadMetricsBinder` to the per-function gauges `function_queue_depth`,
`function_inFlight`, `function_effective_concurrency` and
`function_dispatchable_backlog`. These gauges retire when a removed
function's last physically active attempt finishes draining, not at the
moment it is removed — see `SchedulerConfiguration.schedulerCapacityGenerationListener`.

Two additional gauges, `scheduler_active{strategy=...}` (one per built-in
strategy the artifact was actually assembled with — cardinality bounded by
that count, never by execution/ticket/generation identity) and a
`scheduler_switch_total{outcome=committed|noop|refused}` counter plus a
`scheduler_switch_duration` timer, observe `SchedulerEngine.switchTo` from
outside its own correctness transaction: a throwing observer can never turn a
committed switch into a reported failure or vice versa.

In the SYNC_QUEUE admission profile, `sync_queue_depth` reads the engine's outstanding
reservations, including a provisional claim or submit until settlement. Runtime deactivation stops fresh sync queue admission but does not change
attribution or stop queued work and retries from draining. In other admission profiles, the sync
queue depth is zero.

Image validation is **not** a standalone module: each deployment provider owns
its validator (`KubernetesImageValidator`, `DockerImageValidator`, or
`ContainerdImageValidator`) and
activates it when selected as the deployment backend.

Each module owns its tests and explicit `@Bean` registrations; module packages
are not discovered through application component scanning.

## OpenAPI contract

The API contract is split between `openapi/core.yaml` (the always-present
routes) and a per-module `platform/modules/<id>/openapi.yaml` fragment. A
Gradle-time task (`OpenApiComposer` in the external [NanoFaaS Gradle plugin](gradle-plugin.md)) merges the
core document with the fragments of whatever modules were actually selected
for the build, and packages the result as `META-INF/resources/openapi.yaml`
inside the jar. There is no static `openapi.yaml` at the repository root
anymore: the contract is generated per artifact, so a route whose module was
not selected is absent from both the build and the published contract.

A fragment contributes `paths` and `components`, plus an optional
`x-nanofaas-overlays` list — `{operationId, patch}` entries applied to an
operation already defined elsewhere with JSON-merge-patch semantics (maps
recurse, `null` removes a key, anything else replaces it). Two fragments
defining the same path+method, the same component name, or conflicting
overlay values on the same operation fail the build rather than merging
silently.

An endpoint gated by a runtime property (for example
`/v1/admin/runtime-config`, active only when
`nanofaas.admin.runtime-config.enabled=true`) stays documented in the
contract as long as its module is built in — the fragment describes the
`404` response for the disabled case instead of omitting the path. The
contract reflects what a binary was *built* to serve, not the runtime
toggles of one running instance.

`control-plane:test --tests '*OpenApiRouteCoverageTest'` asserts every
registered route is present in the composed document for the module
selection under test, so contract and routes cannot drift.

## Manual scheduler switching

When a build composes an engine that exposes `SchedulerControl` (task 8's job — plain
`runtime-config` alone does not add one), the `runtime-config` module's admin API gains a
`scheduler` namespace at `/v1/admin/runtime-config/scheduler`, gated the same as every other
admin route by `nanofaas.admin.runtime-config.enabled=true`. It reuses the existing
`{expectedRevision, values}` PATCH envelope; there is no separate execution endpoint.

```bash
curl -fsS http://localhost:8080/v1/admin/runtime-config
curl -fsS -X PATCH http://localhost:8080/v1/admin/runtime-config/scheduler \
  -H 'Content-Type: application/json' \
  -d '{"expectedRevision":0,"values":{"strategy":"shared-queue"}}'
curl -fsS http://localhost:8080/v1/admin/runtime-config/scheduler
```

The `0` above must be replaced with the revision the first `curl` just read — a stale
revision answers `409`. `strategy` must be one of the namespace's own `available` ids
(`per-function` or `shared-queue`, whichever the artifact was built with); anything else
answers `422`. The namespace itself is absent (`404`, on both GET and PATCH) when the
build has no engine exposing `SchedulerControl`.

The PATCH does not return `200` until the switch has actually committed: the admin path
runs off the Netty event loop on a small bounded worker (one in flight, one queued, anything
past that answers `503` immediately rather than opening an unbounded queue), and a refusal
before commit — the target strategy failed to prepare, or the admin queue is momentarily full
— also answers `503` with nothing activated; the previous strategy stays in effect and the
revision does not advance. A client that disconnects mid-request does not trigger a rollback
either way; a follow-up GET always reflects what actually happened.

The switch is manual, effective immediately in both directions without draining pending work
or restarting, and does **not** persist across a restart (`persistence: "restart"` in the GET
response) — the strategy configured at startup wins again on the next boot.

The shared queue examines up to 64 tickets per selection. When that window contains no
runnable ticket, it rotates before the next scan so blocked functions cannot indefinitely
hide ready work further back. Function removal withdraws pending tickets and provisional
claims; a ticket already submitting belongs to its attempt and is left to conclude.
Admission checks the function generation under the engine's gate before inserting a ticket:
removal retires the generation before it drains the engine, so an admission that overlaps a
removal is either drained by it (and reported as `FUNCTION_REMOVED`) or refused before it
becomes a reservation. A refused ticket is rejected to its caller, never reported as removed.

Per-function queue limits are checked atomically with admission. A queue reservation remains
occupied through selection and submit. Reservations still
submitting for a removed generation count against the same function name until their submit
finishes; registering a new generation does not reset that occupancy.

The strategy an instance **starts** on is configuration, not a PATCH: set the environment
variable `NANOFAAS_SCHEDULER_STRATEGY` to one of the artifact's ids (Helm:
`controlPlane.scheduler.strategy`; Compose passes the same variable through, where it has an
effect only on an image built with a queue module). Leaving it empty means "no explicit
selection" — not a third strategy — and the engine then derives the legacy mapping from the
strategies the artifact was built with: both queue modules or `async-queue` alone gives
`per-function`, `sync-queue` alone gives `shared-queue`. An id that no built-in strategy
provides **prevents startup** rather than falling back: `StrategyRegistry#require` refuses it
with `unknown scheduling strategy: <id>, available [...]`, so a typo is a crash loop, not a
silent downgrade to the default. Nothing else about switching is configurable at runtime: the
preparation budget the engine measures against is a compiled constant, and the thresholds a
switch is verified against are frozen in
`docs/experiments/scheduler-switching-2026-09/budgets.json` — they are not keys under
`nanofaas.scheduler.*` and cannot be set through the admin API.

**In a native image, enabling the admin API is a build-time decision.** The admin routes are gated
by `@ConditionalOnProperty(nanofaas.admin.runtime-config.enabled=true)`, which Spring AOT evaluates
while the image is built, so a native artifact compiled without the flag answers `404` on
`/v1/admin/runtime-config` and on this namespace however it is started — passing the property at run
time changes nothing. Set it **before** `nativeCompile` to get a native artifact whose strategy can
be switched over HTTP. The same flag also gates the rest of the admin surface, so "the switch works
in native" and "the native image ships with its admin API off" describe two different builds of the
same sources; the shipped default is off.

## Retry timing and configuration

Retries use capped exponential backoff with jitter. Unmarked upstream 429 and 503 responses may
extend that delay through Retry-After. Function-selected status responses are returned as function
results. Queue deadlines and maximum execution lifetime can end an invocation before another
attempt is eligible; a caller's waiter timeout does not cancel the shared execution.

`maxRetries` defaults to 3: one initial attempt and at most three additional attempts.
Set it to 0 to disable retries. Retryability and attempt limits are the same across
admission profiles; offloaded invocations retain their existing terminal policy.

Configure startup durations through `nanofaas.retry.initial-backoff` (default `100ms`)
and `nanofaas.retry.max-backoff` (default `2s`). Both must be positive finite durations,
and the maximum must be at least the initial value; invalid settings fail startup.
These are global startup settings, with no per-function or runtime update API.
For Helm, use the existing environment override:

```yaml
controlPlane:
  extraEnv:
    - name: NANOFAAS_RETRY_INITIAL_BACKOFF
      value: "100ms"
    - name: NANOFAAS_RETRY_MAX_BACKOFF
      value: "2s"
```

For retry ordinal `n` (starting at 1), the local base is
`min(max-backoff, initial-backoff × 2^(n-1))`. Jitter selects a delay between
half that base and the base, with a minimum of 1ns. With the defaults, the
first three retries wait approximately 50–100ms, 100–200ms and 200–400ms;
further retries eventually use the 1–2s range.

A valid upstream `Retry-After` (delta seconds or HTTP date) is a minimum retry
instant and is **not capped** by `max-backoff`. The later of the local backoff
and that instant wins. Invalid or conflicting hints fall back to local backoff.
Queued retries keep their reservation and spend the delay waiting in the queue;
the delay consumes any remaining queue deadline and execution lifetime. A retry that
could not start in time, because it is due at or after the sync queue's
`max-queue-wait` deadline or after the execution's `max-lifetime`, is not queued:
the execution concludes at once with the failed attempt's own answer, its
`Retry-After` included, rather than expiring later as a queue timeout or
`EXECUTION_EXPIRED`.
For example, a 1s upstream hint can outlast a caller's shorter waiter budget.
That caller stops waiting, while the shared execution can still retry and later
be replayed with the same idempotency key if its other budgets permit.

### Retries without a queue module

Without a queue module, one owned timer schedules retries onto the bounded
executor (2 core / 8 maximum threads, 256 queued). The direct retry owner retains
at most 264 outstanding jobs across waiting timers and executor handoff. Queue
profiles use their engine and do not create this fallback timer or executor.
The bound is a compile-time constant.

This does not enable public asynchronous admission: `:enqueue` still answers
`501` without `async-queue`. If timer admission or the later executor handoff
refuses a retry, the same execution finishes once with its original failure and
releases retained input. So does a retry that finds every concurrency slot of the
function taken when it falls due: without a queue there is nowhere to wait, so
retries here are best-effort and rarely help a saturated function. Use a queue
module when retries must survive saturation. Administrative expiry and owner shutdown remove delayed
work; a caller's waiter timeout does not.

## Abandoned executions and administrative expiry

When an execution exceeds its maximum lifetime, the control plane closes the
shared wait and requests cancellation of its local transport resources. The
execution becomes terminal with the error code `EXECUTION_EXPIRED`:

```json
{"code": "EXECUTION_EXPIRED",
 "message": "Execution exceeded its maximum lifetime before a dispatch outcome arrived"}
```

`GET /v1/executions/{id}` reports this like any other terminal error. It marks an
outcome the platform fabricated because the real one never came, as opposed to a
genuine failure the function reported — worth distinguishing when reading error
rates.

Each dispatched attempt owns a capacity lease tied to the function's registration.
Direct admission, retries and both queue schedulers use this ownership. Removing
and re-registering a function cannot redirect an old completion to the new capacity.
The core tracks registration and concurrency updates even without queue modules.

A non-cooperative transport keeps its lease until its work actually ends;
cancelling a `CompletableFuture` is not evidence that its worker stopped. For
EXTERNAL and DEPLOYMENT, cancellation reaches the HTTP subscriber, including when
expiry precedes handle publication. A shared deployment wake-up future remains
available to other invocations. Cancelling a local HTTP request cannot guarantee
that a remote function stops executing.

Every invocation held by a deployment wake-up waits its own
`nanofaas.deployment.wakeup.timeout`: one that joins a wake-up already under way
extends it, and its protection from scale-down, instead of inheriting what is left.
A replica read that fails is not taken as an answer. If the last reading saw the
function ready, the invocation is served on it. Once the scale-up has been asked
for, the read is retried until the deadline. Only a function seen at zero replicas
fails fast, because no scale-up has been requested yet. A wake-up's fresh read does
not queue behind a periodic refresh that has not started. A wake-up decides to ask
for a replica under the function's lock, against the stored target, so a target the
autoscaler or an operator raised after the wake-up's reading is never lowered. The gauges
`deployment_wakeups_in_flight`, `deployment_wakeup_protected_functions` and
`deployment_wakeup_tracked_generations` show the wake-ups under way.

An offloaded invocation acquires no backend dispatch slot on this plane. Its
transport uses the function's timeout budget; an individual caller's shorter
`X-Timeout-Ms` affects only that waiter's subscription. Administrative expiry also
cancels the outstanding offload subscription.

## Invocation ingress and retained-input measurement

Both `POST /v1/functions/{name}:invoke` and `:enqueue` enforce a finite body boundary
before complete JSON aggregation. A declared `Content-Length` above the boundary is
answered with `413 Payload Too Large` before controller dispatch or rate accounting.
To avoid a TCP reset hiding that status, the server discards the body without
aggregating it for up to one second. It rejects immediately if the declared
length exceeds 16 MiB or the request has an `Expect` header. For chunked or
otherwise unknown-length requests, the control plane counts bytes in each received
`DataBuffer`; the first buffer that crosses the boundary is released, the server-side
body subscription is cancelled, and the response is 413. This basic bounded parsing
happens before controller validation and idempotency replay, so replay cannot bypass it.

`nanofaas.invocation-capacity.ingress-body-bytes` is the single public boundary. NanoFaaS
applies it to the default WebFlux codecs and verifies at startup that the first reader which
can decode `InvocationRequest` exposes exactly that finite limit. A custom reader which takes
precedence but does not expose a compatible bound makes startup fail; NanoFaaS never skips it
and claims that a later reader is active.

Ingress bytes and retained-input bytes are different quantities. Ingress accounting
covers transient transport buffers and bounds how much can arrive before rejection.
The retained-input estimator is a conservative policy for JSON-like scalars and explicit
array representations that an execution may keep. Lists and maps are rejected, including
JDK implementations, because their public logical size does not expose retained backing
capacity; callers must convert them to a bounded array representation and retain only that
representation. Depth, width, visited-node and byte work are bounded; unsupported opaque
values and values beyond a bound are rejected instead of receiving a small token weight. Extra
parser, transport, HTTP-client or retry copies are excluded from that estimate and
require their own physical-copy ownership when P07c wires quotas. Consequently, the estimate does
not by itself claim to cap process RSS, native buffers or remote memory.

## Invocation capacity and admission ordering

The control plane reserves live work before publication. Defaults are finite and calibrated for
the Helm chart's minimum supported 512 MiB control-plane container:

| Property under `nanofaas.invocation-capacity` | Default | Unit / owner |
|---|---:|---|
| `ingress-body-bytes` | 1,048,576 | received request bytes before parsing |
| `executions-global` / `executions-per-function` | 4,096 / 512 | logical execution owners |
| `canonical-input-bytes-global` / `canonical-input-bytes-per-function` | 134,217,728 / 33,554,432 | retained input: JSON text for a structured payload, the Java value for a scalar |
| `waiters-global` / `waiters-per-function` | 8,192 / 1,024 | attached synchronous callers, including replay |
| `max-input-references` | 64 | physical/queue references to one canonical input |
| `retained-input-max-depth` | 32 | bounded estimator depth |
| `retained-input-max-container-entries` | 16,384 | entries in one canonical container |
| `retained-input-max-visited-nodes` | 65,536 | estimator work per invocation |
| `retained-input-max-bytes-per-execution` | 1,048,576 | canonical bytes for one execution/copy |

All values must be positive, each per-function value must not exceed its global value, the
per-execution retained limit must fit both per-function byte budgets, and the ingress value must
fit WebFlux's integer codec limit. Invalid or overflowing configuration aborts startup.

For invocation HTTP requests the ordering is: ingress/body boundary (413), JSON and request
validation, function/rate checks, then idempotency lookup. A genuinely new request claims its key
when present,
prices and bounds the input, reserves execution and canonical-input ownership, and publishes the live
record before a synchronous waiter is admitted. If waiter admission fails, that newly published
record, key claim and both owners are rolled back before the 429 response. A replay does not create
or publish any of those owners; it only reserves its own transient waiter before attaching to the
existing live or archived result. Async admission has no waiter and publishes to its queue only
after the new execution/input owners exist. Thus replay cannot bypass body validation or waiter
capacity, but it does reuse the existing execution and canonical input. A 413 is not overload.
Saturated execution, canonical-input or waiter capacity returns 429 with
`Retry-After: 1` and the stable body
`{"error":"INVOCATION_QUOTA_EXCEEDED","message":"Invocation <resource> quota exhausted","resource":"execution|input|waiter"}`.
Other key, rate or queue saturation retains its existing 429 contract.

When the optional runtime-config module is enabled, its `control-plane` namespace can change the
four global/per-function quota pairs. Lowering a cap below current occupancy does not evict,
reassign or hide existing owners: new reservations are refused until drain brings usage within
the new limit. Raising a cap takes effect immediately and does not change the generation recorded
on an existing reservation.

These counters cover retained JVM objects the control plane owns. Parser scratch space, Netty
native buffers, HTTP connection-pool buffers, thread stacks, JVM/native overhead and remote
function memory are excluded. The ingress codec bounds parser aggregation; the owned HTTP pool
and function timeout bound transport concurrency/lifetime. The figures therefore provide an
admission envelope, not a whole-process RSS or remote-memory guarantee.

## Idempotency and outcome retention

A request may carry an `Idempotency-Key` header on `:invoke` and `:enqueue`.
The key is bound to the execution it admits for the execution's whole life,
and that binding is never allowed to become re-acquirable while the answer it
points at could still be served.

The key goes through three states, each with its own expiry derived from
`nanofaas.execution-store`, never configured separately:

- **pending** — claimed but not yet published; expires after `max-lifetime`,
  the same ceiling as a stuck execution.
- **published** — bound to a live execution; expires after `max-lifetime`,
  so the key and the execution die together if the dispatch never returns.
- **terminal** — the execution settled; this is the tombstone. Its retention
  is `ttl` and starts at *completion*, not at publication, so a long execution
  that completes just before `max-lifetime` still keeps its key for the full
  outcome-readability window.

Dedup and payload retention are decoupled. When an outcome is evicted for
capacity (`max-outcome-bytes`) before its window ends, the terminal key survives
as a light tombstone (execution id + expiry). A replay of that key does **not**
re-run the function: it returns an explicit `410 Gone` with the
`X-Execution-Id` header, so the caller can tell "ran, but the answer is gone"
from "never ran".

The number of keys/tombstones is bounded by `max-keys`, separate from the
outcome budget so a byte-budget on outcomes never silently evicts dedup
protection. At budget exhaustion a **new** keyed admission is refused with
`429 Too Many Requests` before dispatch; replays of keys already held remain
serviceable.

A duplicate that finds its key still **pending** (another request is admitting
it) waits for that claim to be published, for at most the function's
`timeoutMs`. Past that it stops waiting and gets `409 Conflict` with error code
`IDEMPOTENCY_KEY_IN_USE`; the client may retry the same key later.

Outcome weights include keys, backing arrays and container overhead. Freezing and
weighing share one bounded traversal, and the cache reuses that weight. Opaque or
mutable numeric types, cycles and structures beyond the traversal budget are
not retained; idempotency tombstones still protect them. Oversized arrays are
rejected before copying. The legacy `116 B` multiplier derives a default byte
budget; it does not guarantee that `max-outcomes` readable responses fit. More
conservative accounting can therefore retain fewer results at the same budget.

Relevant settings under `nanofaas.execution-store`:

| Key | Default | Meaning |
|-----|---------|---------|
| `ttl` | `5m` | Terminal key retention and readable-outcome retention, from completion |
| `sync-ttl` | `30s` | Retention of an unkeyed sync outcome (answer already handed back) |
| `max-lifetime` | `30m` | Live key/execution ceiling for a stuck dispatch; registration and `PATCH` refuse (`400`) a function whose `timeoutMs x (maxRetries + 1)` does not fit inside it |
| `max-outcomes` | `100000` | Derives the default byte budget (`x 116 B`); not enforced as a count cap |
| `max-outcome-bytes` | `0` | Outcome byte budget (capacity eviction); `0` = derived from `max-outcomes` |
| `max-keys` | `100000` | Key/tombstone budget (refuses new keyed admissions when exhausted) |

When the Actuator `info` endpoint is enabled, `/actuator/info` reports the
effective `ttl`, `syncTtl`, and `maxLifetime` under `executionStore`. These are
the normalized values used by the running stores, including the clamp that
keeps `syncTtl` at or below `ttl`.

## Build metadata

`GET /modules/build-metadata` (module `build-metadata`, see
`platform/modules/build-metadata/README.md`) reports what this binary was
built from and what it is running on: version, full git revision, dirty
working-tree flag, selected modules, build type/variant/optimization, base
OCI images, and runtime architecture/kernel/JVM facts. The Dockerfiles set
`NANOFAAS_BUILD_BASE_IMAGE` / `NANOFAAS_RUNTIME_BASE_IMAGE` from their
`BUILDER_IMAGE` / `RUNTIME_IMAGE` build args so the reported base images
match whatever base an image was actually built with. Every field is
nullable; missing data is JSON `null`, never a sentinel, and never blocks
startup.

## Persistent function catalog

Removal hides a function from public lookup while teardown runs, but retains its
recovery record until that function's durable deletion commits. A concurrent
registration, update or removal of another function cannot save a snapshot that
prematurely drops it. A failed catalog save leaves the recovery record intact;
rollback restores public availability only when the backend can be reconciled.
A crash before the final delete commit can therefore cause restoration of the
old desired deployment on restart, even if teardown had already completed.


The control plane persists its function catalog to a JSON file and restores
it at startup. The path is configured with `nanofaas.registry.path`
(environment variable `NANOFAAS_REGISTRY_PATH`); the default is
`build/nanofaas/functions.json`.

#### Upgrading legacy function registrations

Before upgrading, back up the catalog and check the requested and effective
execution modes in `GET /v1/functions`. Remove obsolete `LOCAL` test functions
using the previous version. To keep a function, register it again with an
explicit `EXTERNAL` endpoint or a managed `DEPLOYMENT` image and provider.
The previous identity response did not establish which target to use.

A catalog containing `LOCAL` or test-only `ECHO` fails to load. The file stays
intact. If startup has already failed, use the previous binary with the
original file to complete the migration. Keep test catalogs separate from
production volumes.

#### Restore semantics

An absent file is a normal empty first start: the
registry starts empty. A file that is unreadable, corrupt, or whose schema
version is unsupported aborts startup — the control plane refuses to serve a
partially restored catalog. Restoration replays each managed function against
the exact backend recorded in the catalog (`requireBackend`), never against a
different backend or as an unmanaged function. A function whose reconcile
fails there, because its backend is gone or did not answer, does not block
startup: it keeps its catalog entry, stays out of `GET /v1/functions`, and
answers `409 FUNCTION_APPLICATION_PENDING` to invocations, updates and scaling.
The control plane retries its reconcile every
`nanofaas.registry.restore-retry-interval` (default `30s`) and publishes the
function as soon as one succeeds. Deleting it meanwhile ends the retries.

Resource requests and limits survive catalog round trips. The derived validation
property `resources.requestWithinLimit` is not written. Catalogs from earlier
versions containing that property are accepted without manual editing; its value
is ignored and validation is recomputed from the actual requests and limits.
The next catalog mutation writes the corrected representation. Unknown resource
configuration fields and invalid resource values still fail restoration.

**Security.** The catalog serializes each function's spec, including its
environment variables, in plaintext. On POSIX the parent directory is written
with mode `0700` and the file with mode `0600` (owner-only), and writes are
atomic (temp file + rename) so a crash cannot leave a truncated catalog. The
control plane runs as the distroless non-root user (UID/GID `65532`); treat
the backing volume as sensitive and secure it accordingly, and back it up —
it is the source of truth for registered functions.

**Helm.** The chart mounts a persistent volume at `/var/lib/nanofaas` and sets
`NANOFAAS_REGISTRY_PATH=/var/lib/nanofaas/functions.json`. Tune it with
`controlPlane.persistence.{enabled,size,storageClass,existingClaim}`; setting
`existingClaim` reuses an operator-provided PVC and suppresses the chart's own
PVC, and `enabled: false` falls back to an `emptyDir` (state lost on pod
restart).

**Docker Compose.** The `control-plane-data` named volume is mounted at
`/var/lib/nanofaas` and `NANOFAAS_REGISTRY_PATH=/var/lib/nanofaas/functions.json`
is set; the volume survives `docker compose down` unless removed explicitly.

**Limitations (MVP).** Registration is not journaled: a crash between the
durable catalog write and the provisioning of a managed function's resources
can leave a catalog entry whose backing resources were never created (an
orphan). Restoration only reconciles the functions recorded in the catalog;
unrelated residual Kubernetes resources or containers left over from an
earlier run are not swept at startup.

### Function-management error responses

Function registration, lookup, update, deletion and replica operations return
JSON errors with `error` (a stable string code) and `message`; validation failures
also include `details` as an array of strings. Codes include `BAD_REQUEST`,
`SERVICE_UNAVAILABLE`, `FUNCTION_NOT_FOUND` and `FUNCTION_ALREADY_EXISTS`.
Existing image-validation and pending-removal/application codes are preserved.
See `ApiError` in the core OpenAPI contract.

Compatibility: management errors that formerly returned a plain string or an
empty 404/409 body now return this JSON object. Status codes and successful
responses are unchanged; successful deletion remains 204 with no body. Consumers
should branch on the status/code and may display the message. The CLI already
preserves the server body in its error diagnostics and requires no parser change.

Runtime `/invoke` errors and execution/callback result envelopes are distinct:
their error value remains an object with `code` and `message`. Application output
and function-selected status codes are not converted to a management error.

### Direct managed dispatch

The `readiness-timeout` and `readiness-poll-interval` settings under
`nanofaas.container-local` and `nanofaas.containerd` accept durations up to
`9,223,372,036,854,775,807` nanoseconds. The same limit applies to the
containerd availability, stop, and CNI plugin timeouts. Startup rejects
larger values.

For `container-local` and `containerd`, the control plane reserves a ready replica
in memory and invokes its SDK directly with the shared `WebClient`. Round-robin
selection enforces per-replica capacity; the execution runtime retains the global
function admission limit. There is no per-function listening socket, HTTP client,
or executor. Runtime observation uses one client and executor shared by the provider.
Kubernetes continues to use its Service; `EXTERNAL` keeps its own endpoint.

Local managed registrations now return `endpointUrl: null`. Clients must use
`POST /v1/functions/{name}:invoke` (or the asynchronous public API), not a saved
proxy URL. The CLI already invokes through these public routes. During catalog
restore the provider replaces the old proxy endpoint with null and refreshes the
internal deployment-instance identity while retaining healthy containers and their
persisted prefix. Old-generation attempts cannot acquire a replacement deployment.

The removed `nanofaas.container-local.proxy.*` settings no longer apply. Request
size validation remains at `nanofaas.invocation-capacity.ingress-body-bytes` and
response buffering remains bounded by `nanofaas.http-client.max-in-memory-size-mb`.
The single invocation timeout covers allocation waiting, transmission and response
decoding. Accepted one-shot attempts retain their deadline through quiescence;
cancellation before sending returns their reservation. After sending, a physical
slot is reusable only after a correlated SDK release observation. An uncertain
execution cannot be sent to another replica by an internal retry.

### Local container ownership and recovery

New container-local replica names contain a bounded readable slug and a digest of the original function name. Names that differ by case, punctuation or Unicode therefore have distinct container identities. A preexisting name is a creation conflict: the adapters never remove it merely to make room for a new container. Failed startup cleanup is limited to resources whose ownership is positively established.

Catalog recovery also accepts the previous container-local prefix when discovery confirms the exact function and namespace labels. The recovered prefix remains attached to that deployment, including later scale-up, so upgrading the control plane does not rename or replace healthy replicas. Containerd retains its existing naming scheme.

Scaling publishes the actual remaining replica set even when a container operation fails. Successfully removed replicas immediately leave the replica pool; failed removals remain tracked for a retry. A retry resumes from this state rather than rolling back completed operations. Occupied or quarantined one-shot replicas keep their physical leases and drain state across replica-pool refreshes. The original scaling error remains primary; a replica-set publication error is attached as a suppressed exception.

The CLI backend propagates failed managed-container discovery instead of treating it as an empty inventory. Failed `rm -f` retains ownership unless a separate successful container-name inventory proves that exact container is absent; daemon errors, timeouts and error text alone do not confirm removal. Partial deprovision remains pending until discovery and cleanup succeed.

### Warm completion over HTTP

A warm attempt concludes from the HTTP response of the runtime's `POST /invoke`, for
synchronous invocations and for queued ones read by polling alike. SDK runtimes no longer post
a completion callback, and the providers no longer give function containers a `CALLBACK_URL`:
`nanofaas.k8s.callback-url`, `nanofaas.container-local.callback-url`,
`nanofaas.containerd.callback-url`, the chart's `controlPlane.callbackUrl` and
`NANOFAAS_K8S_CALLBACKURL` were removed. An old configuration that still sets one has no effect:
the control plane logs a warning naming the key at startup, and the chart's install notes name
`controlPlane.callbackUrl`.
A `CALLBACK_URL` in a function's own `env` is still dropped. `POST
/v1/internal/executions/{executionId}:complete` remains for the one-shot watchdog and for warm
images from before this change during a mixed upgrade: an attempt concludes once, and a
duplicate or stale completion, by callback or by response, changes nothing.

Upgrading the control plane before rebuilding function images is safe: results still come
from the HTTP response, which every earlier SDK also returned. Replicas created before the
upgrade keep their `CALLBACK_URL` (the Kubernetes provider creates Deployments and never edits
them) and keep calling back; those callbacks are deduplicated as above. Replicas the new
control plane creates get no `CALLBACK_URL`, and an old image there is noisy but correct: the
Java Spring and Java Lite runtimes log `CALLBACK_URL not configured, skipping callback` at WARN
on every invocation, and the Rust runtime counts every invocation in
`nanofaas_runtime_callback_drops_total`. Both stop once the image is rebuilt with the current SDK.

An unmarked runtime error never reaches the caller with the runtime's own status. A runtime's
`500 HANDLER_ERROR` becomes `502 EXTERNAL_ERROR` once the configured retries are spent; a
runtime's `400 INVALID_JSON` is the answer to a malformed body sent to `/invoke` directly, which
the control plane never sends: it validates the public request itself. A response lost after the
request reached the runtime is retried under the same `X-Execution-Id` with the next
`X-Dispatch-Attempt`, so the handler may run again for an execution whose first run finished.
A result that only an SDK callback used to carry is now lost with its response; handlers must
remain idempotent per execution ID.

External invocation failures use meaningful HTTP statuses: unmarked upstream429 and503 retain those statuses; an upstream timeout uses504; other upstream protocol or transport failures use502. Canonical SDK saturation/stopping errors retain RUNTIME_HANDLER_SATURATED, RUNTIME_CALLBACK_SATURATED (sent only by images from before HTTP-only completion) or RUNTIME_STOPPING and their messages. Valid Retry-After hints survive terminal publication and idempotent replay, as well as peer forwarding. These error envelopes have status error and never carry X-NanoFaaS-Function-Status; handler-selected responses still carry that marker. Configured retries occur before the terminal response. A504 does not establish the physical outcome.

A dispatch the control plane itself cannot send, because no managed replica is admissible or its
own connection pool has no room left, is a `503 RUNTIME_HANDLER_SATURATED`, never a 502 that
blames the function. Each call is bounded by its function's `timeoutMs`: the dispatch client has no
read timeout of its own, so an offloaded function with a longer timeout is not cut short. A plain
2xx answer whose body is neither JSON nor `text/plain` (an image, a PDF, a body without
`Content-Type`) is the function's output: it arrives base64-encoded, with `encoding: "base64"` and
the original `Content-Type` in `headers`, as a binary handler result does.

### Completion latency by invocation path

With the `advanced` or `soak` metrics profile,
`function_completion_latency_ms` records the original admission-to-terminal
execution duration, including queue wait and retries, once per execution.
Prometheus exports `_seconds_bucket`, `_seconds_count`, and `_seconds_sum` with
bounded `function`, `path` (`sync`/`async`) and `outcome`
(`success`/`error`/`timeout`) labels. Timeout outcomes use the engine's `TIMEOUT`
or `*_TIMEOUT` error codes. The existing terminal duration has millisecond
resolution. The timer is diagnostic and is denied by the `basic` profile.

This is server-side conclusion latency, not async ACK latency or client-observed
network latency. Rejected admissions and idempotent replays do not create new
completion observations. Histogram percentiles are bucket-based estimates;
keep outcome populations separate and retain counts for unfinished/error work.
Function removal removes these meters too. Existing aggregate latency timers
used by control loops retain their original names, tags and recording behavior.
