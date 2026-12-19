# One-shot offload in NanoFaaS

This optional offload mode implements the base decentralized auction from the
pinned optimizer branch. There is no local search or hierarchical/PG variant.
NanoLab workflows, Multipass provisioning and scientific Azure experiments are
separate later phases. All measurements in local NanoFaaS tests are diagnostic.

Load the `offload`, `forecasting`, `p2p-discovery` and local deployment modules.
Enable one-shot explicitly with `nanofaas.offload.one-shot.enabled=true`. Startup
rejects it, naming what is missing, when the build has no `p2p-discovery` module or no
forecast source (the `forecasting` module with `nanofaas.forecasting.enabled=true`).
Set bootstrap `auction-budget`, `peer-timeout`, `solver-budget`,
`preparation-budget`, `clock-threshold` and `clock-max-age` as durations. Configure
an explicit P2P invocation URI and the future external-arrival forecast provider.
Disabled one-shot preserves ordinary offload. Clock health comes from an external
UTC-offset measurement, never from network RTT.

Register eligible functions on the local container backend, using digest-pinned
images, explicit CPU and memory limits, HTTP runtime and physical SDK release
proof. Set `NANOFAAS_ONE_SHOT_PROFILE=true`, SDK
`NANOFAAS_MAX_CONCURRENT_HANDLERS=1`, and `STATIC_PER_POD` with
`targetInFlightPerPod=1`. The function-wide concurrency ceiling must cover every
possible replica count in the optimization budget. Keep nonselected workloads
outside this explicitly reserved function-pool memory budget; account OS,
control-plane and other workloads separately when assigning that budget.

Calibrate warm physical handler occupancy before experiments. Upload a version 1
service profile from `docs/contracts/one-shot/service-profile.schema.json` using
`PUT /v1/admin/offload/one-shot/profiles/{id}`, `If-Match: 0` on first installation
and `X-Content-SHA256: sha256:<hash of the exact uploaded bytes>`. The content hash
verifies upload integrity; image/input/environment hashes identify calibration
scope. Record sample statistics, cold-start exclusion, co-location, raw sample
hash and validated replica range. The current exact solver may choose any count
from one through floor(pool-memory/function-memory); the calibration range and
function-wide cap must cover that entire range. Unsupported partial ranges are
rejected instead of silently extrapolated.

Profiles must match image digest, CPU, memory, runtime/backend, fixed workload
input hash, environment fingerprint and purpose. A measured Multipass profile is
eligible only for compatible `workflow-validation` runs. Scientific experiments
require their own compatible measurement on the experiment target. Synthetic
profiles need `allowSynthetic=true` and are restricted to workflow validation;
no API converts synthetic evidence into real evidence. The synthetic example in
`docs/contracts/one-shot/examples` documents shape only and contains no usable
image or scientific measurement.

Install configuration through `PUT /v1/admin/offload/one-shot/config` with the
expected `If-Match` revision. It includes generation-scoped function identities,
cloud URI, pool MiB, flow quantum q, explicit period and lead time, preparation
budget, round/peer/queue/solver limits, utilization/utility coefficients and burst
limit. Rates are requests/s; only load and physical demand are converted to grid
units. Oracle input must lie exactly on the q grid. EWMA sub-grid residual goes to
cloud. Frozen inputs retain one configuration/profile revision and compatible
oracle revisions throughout an auction; updates apply to the next preparation.
An owned function cannot leave the managed group until positive drain/release.

The base auction already sends aggregate bids containing price and integer flow
quantity, grouped by neighbor and function within a round. For example,
`price=0.01, quantity=2000` with `q=0.001` represents 2 requests/s; the seller can
accept a smaller quantity. All records for a neighbor share one batch per round
phase, including empty phase closures. Increasing flow units does not add bid
records or batches. Prices and quantities can change between rounds. See
[aggregate bids and round traffic](one-shot-coordination.md#aggregate-bids-and-round-traffic)
for grouping, message counts and batch bounds.

Report clock offset and its original measurement time with
`PUT /v1/admin/offload/one-shot/clock-health`. Old reports cannot advance freshness;
future-dated reports are rejected. For deterministic tests use
`POST /v1/admin/offload/one-shot/epochs/{epoch}/prepare` with `{startsAt, endsAt}`
while `scheduled=false`. The half-open UTC window must match the configured
period, lie in the future and use monotonically increasing epoch IDs on all
participating nodes. Trigger every neighbor within the preparation window.

The full operational budget (auction plus physical preparation) must fit the lead
time and at most the configured small fraction of the period (maximum 0.2,
typically 0.1). There is no default one-minute period. Scheduled mode requires at
least 20 complete successful samples with twice the observed p99 below both the
fractional period allowance and lead time. Sampling is bounded to 128 runs and
qualified against calibration, function/flow/resource identities and neighbor
incarnations. These local qualification samples cannot choose an Azure period.
Scheduling uses the explicit UTC anchor and period; manual triggers conflict with
scheduled mode. Membership or profile changes invalidate qualification; unhealthy clock reports block runs.

`GET /v1/admin/offload/one-shot/status` exposes preparation state, clock health,
configuration revision and the active ready plan. `GET .../epochs/{epoch}/events`
accepts `after` cursor and `limit` (1..1000); retention is 10000 node-global events.
The envelope includes schema version and content hash. Each event follows the
version 1 event schema; page entries add cursor and full operational duration.
Solver, auction, qualified full operational durations and bounded status counters
are separate metrics. Auctions execute exactly `negotiation.maxRounds` rounds
on every peer and report `FIXED_ROUNDS_COMPLETED`; local stability does not stop
the protocol early. Timing qualification measures this bounded algorithm, not
time to convergence. Deadline, failure, cancellation, legacy round-limit and
degraded readiness never count as complete qualified duration samples. Node/epoch IDs
belong in events, never metric labels.

Ownership persists across lease expiry and uncertain preparation. After every
announced/active window ends, `POST .../drain-and-release` releases it only when the
runtime positively proves physical drain. Unknown execution status quarantines
capacity and does not free it on an HTTP timeout. See
[coordination and preparation](one-shot-coordination.md) for readiness protocol
and memory overlap behavior, and the phase-A handoff dossier for test commands.

## Native invocation routing

External arrivals draw LOCAL, a confirmed peer or cloud with probabilities
proportional to their planned rates. There are no local, inbound or outbound
rate token gates. An unavailable/changed peer goes to terminal cloud before any
peer dispatch. The legacy `burst` field remains validated for payload compatibility
but has no effect on roulette routing. Each execution pins
its route once; local pressure and retry never choose another destination, and a
remote error after sending never produces a second cloud attempt.

The sender sets native HTTP headers `X-NanoFaaS-Offload-Version: 1`,
`X-NanoFaaS-Offload-Origin: node@incarnation`, `X-NanoFaaS-Offload-Epoch`,
`X-NanoFaaS-Offload-Assignment`, plus `X-NanoFaaS-Offload-Hop: 1`. The dedicated
cloud uses assignment `cloud`; it executes locally and never forwards again. A
peer accepts only its confirmed assignment, current buyer incarnation and epoch,
then enters ordinary local queue admission without drawing a destination.
Missing, duplicate or inconsistent native metadata
is rejected; any hop marker, including malformed legacy values, prevents another
hop. Function payload headers cannot supply these control-plane fields.

For forwarded responses, `X-NanoFaaS-Terminal-Execution-Id` identifies the
independently assigned execution on the destination control plane. The ordinary
`X-Execution-Id` and response `executionId` continue to identify the origin.
NanoLab uses the terminal ID to query physical SDK release proof without inventing
completion from client latency. The gateway generates this metadata from a valid
remote response, replaces handler-supplied values, and excludes caller-supplied
values from forwarding. Handler errors retain the terminal ID through completion
and outcome retention; missing or invalid remote IDs never generate it. An ID by
itself proves neither handler start nor physical release.

Remote transport and unmarked HTTP failures return 502 or 504 with the
`OFFLOAD_FAILED` error body and the gateway's message, while retaining
`X-NanoFaaS-Offloaded`. An explicit remote 429 admission refusal therefore stays
observable instead of becoming a bodyless 502. This does not assign a terminal
execution ID, claim handler execution, retry the request or change native quotas.
Other remote failures and timeouts can still have ambiguous physical outcomes.

Calibration input hashes identify the exact JSON input, serialized with sorted
map keys and properties using the platform Jackson mapper. Selected functions
reject other inputs, so tests must send the calibrated fixed workload. Trusted
`X-NanoFaaS-Execution-Node` travels separately from handler-provided headers and is
preserved through remote completion and idempotent replay. It is absent on
infrastructure failures where execution was not attributed. A failed handler can
still have an execution node: the managed replica reservation accepts only physical runtime
evidence matching execution ID, attempt and incarnation, with an explicit boolean
`handlerStarted: true`. Rust sets that flag after typed input validation, immediately
before invoking the handler. `ACTIVE` and `RELEASED` alone describe physical slot
occupancy; a released admission can free the slot without attributing execution.
Missing, false or nonboolean start evidence does not attribute execution. The dispatcher ignores backend `X-NanoFaaS-Handler-Executed` headers and consumes
correlated evidence directly from the provider reservation; no HTTP header grants
execution attribution, including on EXTERNAL endpoints. Admission refusals,
unknown observations and stale attempts do not supply execution attribution.

## Real local cluster gate

The JVM and native recipes select `offload`, `forecasting`, `p2p-discovery`,
`container-deployment-provider` and `build-metadata`. `controlPlaneModules=all`
selects the default Kubernetes provider and is a separate compatibility gate.

The two Java recipes build only the server. They no longer package the
Rust workload with `assembleRecipe`. Build the workload separately from
[nanofaas-functions](https://github.com/Nanofaas/nanofaas-functions).
The JVM and native cluster tests use the same local image. The Java physical
proxy tests run the host binary from the same sources.

From the Java repository root, use a fresh catalog checkout. This requires
Git, Python 3.12+, Rust with Cargo and Docker. Use the same functions commit as
the `one-shot-catalog` checkout in `.github/workflows/gitops.yml`.

```sh
catalog=$(mktemp -d)
git clone --no-checkout https://github.com/Nanofaas/nanofaas-functions.git "$catalog"
git -C "$catalog" checkout --detach 89227ac1aef5d9c6d81a3a516337be29cd5d9388
git -C "$catalog" submodule update --init --depth 1
python3 "$catalog/scripts/prepare.py" one-shot-workload/rust
workload="$catalog/functions/one-shot-workload/rust"
(cd "$workload" && cargo --config .nanofaas/config.toml build --locked --offline --release --target-dir target)
export NANOFAAS_ONE_SHOT_WORKLOAD_BINARY="$workload/target/release/one-shot-workload"
./gradlew :container-deployment-runtime:test --tests '*RustPhysicalProxyTest' --rerun
docker build -t nanofaas-one-shot-workload "$workload"
```

The preparation step checks the SDK pin and Cargo lockfile, then stages
dependencies in the workload directory. Keep the checkout until the physical
proxy tests finish. The cluster tests use the image already built above.

```sh
./gradlew :control-plane-modules:offload:oneShotE2e -Precipe=recipes/one-shot-local-jvm.yaml -PnanofaasRole=java
./gradlew :control-plane:nativeCompile -Precipe=recipes/one-shot-local-native.yaml -PnanofaasRole=java -PnativeParallelism=2 -PnativeBuildMemory=4g
./gradlew :control-plane-modules:offload:oneShotE2e -Precipe=recipes/one-shot-local-native.yaml -PnanofaasRole=java -DoneShot.controlPlaneBinary="$PWD/platform/control-plane/app/build/native/nativeCompile/control-plane"
```

Use JDK 25 for JVM execution and the GraalVM version pinned in
`gradle.properties` for native compilation. Docker and the fixture image are
required; unavailable prerequisites fail the test. Four real control planes
share one Docker daemon, using distinct `nanofaas.container-local.namespace`
values for creation, discovery, recovery and cleanup. The harness obtains the
immutable local image ID from Docker; raw `sha256:…` image IDs are eligible only
when inspection confirms that exact local image. Registry digest references
remain supported, and mutable image tags retain their normal pulling behavior.

The scenario loads synthetic profiles and oracle traces, executes the actual
auction, prepares physical replicas, then checks local/peer/cloud execution,
idempotent replay and total physical occupancy samples. The next epoch changes
arrivals, pauses one replica during readiness and removes another peer before
routing. Logs, plans, events, responses and runtime metrics are retained under
`platform/modules/offload/build/test-diagnostics/`. Its 120-second period and
5-second auction budget are diagnostic bounds, not timing qualification or a
scientific calibration. NanoLab is not needed for this gate.

Spring AOT resolves conditional beans at build time. Build the enabled native
recipe to include one-shot and forecasting. Runtime disable still removes the
router and returns HTTP 404 from their administrative endpoints, including on
the terminal cloud using the same binary. A baseline native composition built
without these features cannot enable them later through a runtime flag.

`assembleRecipe -Precipe=recipes/one-shot-local-native.yaml -PnanofaasRole=java` uses the container
builder for a Linux server image. An explicit `:control-plane:nativeCompile` compiles a
host executable for the process gate. The harness exercises Docker CLI and
Docker Java adapters in different nodes, with the same physical protocol.

Packaged one-shot recipes select the Docker Java adapter: distroless control-plane images do not contain the Docker CLI. Supply access to the Docker daemon and a runtime host/network configuration from which published function ports are reachable; the local process harness supplies its own explicit adapter and host settings.

### Automatic schedule grid

The first automatic epoch claim freezes `(anchor, period)` for the lifetime of the process, including failed preparations. Later changes return HTTP 409 (`ONE_SHOT_CONFLICT`) without consuming the configuration revision. Disabling scheduling, draining ownership, or stopping and starting the lifecycle does not reset this fence. Other settings may change when their existing eligibility and timing qualification checks pass.

To change the grid, disable scheduling and drain commitments and physical executions on all peers, then perform a coordinated restart with the same new anchor and period and collect 20 complete timing samples again before enabling automatic scheduling. Before the first automatic claim, grid changes remain possible only when every scheduled configuration selects an epoch above the coordinator’s last prepared manual epoch; this includes scheduled-to-scheduled updates. Stale candidates return 409 without consuming a revision. Enabling scheduling must also wait for any active manual preparation.

Each automatic claim registers its cancellation ownership before input pinning. Stopping the lifecycle cancels that claim even when subscription initialization has not finished; a later start cannot resume the cancelled preparation. Pinned input and the busy flag remain owned until cleanup completes.

### Incomplete confirmations during observation

Logical activation publishes the safe local allocation before READY/ACK exchange.
If confirmation time expires afterwards, activation returns `DEGRADED` with that
usable plan; unconfirmed outbound quantity retains terminal cloud fallback. A
failed physical transition or lost ownership still returns `FAILED`.

`PlanActivation.diagnostics` reports each assignment's negotiated and confirmed
quantity, node/session/epoch/round and function identities, UTC observation time,
monotonic offset, local READY/ACK observations and reason. `ackSent=true` with
`ackResponseReceived=false` does **not** establish whether the seller received
the ACK. An unused seller reservation can coexist with buyer cloud fallback.
Quantities are flow quanta and `residualCloudRate` is requests/second, not actual
executed requests. Older results without diagnostics remain readable in NanoLab.

Configured confirmation RPCs use `negotiation.peerTimeout`, capped by remaining
preparation time and remaining sends. The observation profile uses 5 seconds;
physical preparation remains 10 seconds. Configuration fractions accept finite
values in `(0, 1]`; auction plus preparation must still fit lead time and period.
Full readiness remains required for timing qualification. The explicitly
observational NanoLab workflow records partial readiness without treating it as
a failed experiment procedure.

## Queue admission and experiment measurements

The sync queue enforces both `FunctionSpec.queueSize` for each function and
`sync-queue.max-depth` for the node, atomically in the existing scheduler.
These are ceilings, not reserved shares. Local and validated neighbor work
use the same admission; a full queue rejects without forwarding again.
Estimated-wait and queue-deadline controls still apply.

`sync_queue_depth{function=...}` counts queue reservations (pending, claimed and
submitting until dispatch submission settles), not running handlers. The empty
function label is the global series; do not add it to the per-function values.
`sync_queue_capacity` exports both ceilings. The existing rejection total is
preserved; `sync_queue_rejected_by_reason_total{function,reason}` distinguishes
admission rejection reasons. Counters start at zero and reset on function
re-registration/process restart. Expiry of already admitted work is a queue
event, not an admission rejection.

See [roulette validation and telemetry](testing/one-shot-roulette.md) for event
semantics and the comparison protocol.
