# Control-plane migration and verification

Reference revision `34007c278`, Java 25 on macOS arm64.
See [module boundaries and layout](module-boundaries-and-layout.md) for the ownership rules.

## Migrating integrations

* Build the application from `platform/control-plane/app`. The Gradle task path remains `:control-plane`. Its JAR and native executable now live below `app/build`. The bootstrap and persistence adapters use the registry and catalog contracts in `core/services`.
* The mandatory APIs are in `platform/control-plane/core`. Optional APIs live in `platform/modules/<id>/api`. An external module should declare the APIs it consumes. A same-name fork does not replace a declared dependency implicitly.
* Under `it.unimib.datai.nanofaas`, import `RetryScheduler` and `PlannedInvocationRoute` from `executionruntimeapi`. The core can still retry direct invocations. Queue strategies use `:scheduler-api`. The queue engine is `platform/libs/scheduler`. A deployment provider can use `:deployment-provider-api` without any other provider installed.
* The app fallback implements `controlplaneapi.service.AdmissionGateway`. Admission policy and wait estimation belong to the sync-queue module. Workload observers use `controlplaneapi.observation`. The app uses `InvocationRouter`, `RemoteInvocationException` and the shared forwarding context in `controlplaneapi.routing`. The offload module owns its gateway and forwarding behavior. Recompile consumers of moved types.
* One-shot routes and schemas require the built-in offload, peer discovery and forecasting integrations. Ordinary forwarding remains available with a smaller selection. The runtime-config bridges are compiled only when runtime-config is selected.

## Verification record

| Check | Local evidence |
| --- | --- |
| Full platform JUnit inventory | 2,477 passed and 10 skipped before the move. 2,500 passed and 10 skipped at `ea63465d0`. All previously passing cases accounted for. Only current platform projects contribute to this count. It excludes SDKs, sample functions and build tooling. |
| Test selection | In a full checkout, async alone ran 96 scheduler cases across 11 suites. Selecting both queues ran 169 cases across 14 suites. Offload alone ran 32 cases. The composition with both queues, forecasting and peer discovery ran 192 offload cases. |
| Comparison | `scripts/compare_recipe_cases.py` compared per-project JUnit cases with 108 explicit mappings. They cover 43 moves, 3 path fixtures and 62 scheduler display names containing object identities. Six repeated display names were disambiguated by occurrence within the same XML suite on both sides. |
| Static analysis | `releaseChecks` passed. Four existing SpotBugs findings follow their changed constructor identities. The [baseline notes](../../config/spotbugs/README.md) describe their scope. |
| Selection and artifacts | Core works with the modules directory absent. Only selected optional integrations contribute classes, CLI commands and OpenAPI. The complete one-shot composition contributes 10 paths and 8 schemas. An external offload fixture retains its own fragment. |
| Packaging | The two JVM images started locally and passed the direct retry scenario below. The base Helm chart and the shared-queue override rendered successfully. |
| Native executable | The full composition passed the 400 and 404 response checks, retry and metric probes, both CLI clients and shutdown. Netty fell back to the system DNS resolver on macOS. |
| CLI | All three CLI distributions passed archive verification. The Java and Rust core CLIs each listed both functions on each core server. |

The retry probe in `scripts/scheduler_artifact.py` starts a loopback upstream.
With no queues, enqueue returns 501. One EXTERNAL invocation succeeds on
attempt 2. A second returns 429 after attempts 1, 2 and 3. In the cross-server
check the upstream also sent `Retry-After: 1` on 429. Java and Rust preserved
the header and returned `EXTERNAL_ERROR`. Their Prometheus samples for
`function_retry_total` were 1 and 2. Compare HTTP header names case-insensitively
and metric values numerically.

## Reproducing the checks

Run from the repository root with Java 25, Docker, Helm and GraalVM installed.
The selection script builds temporary checkouts for sparse scenarios. The
direct-selection check uses a complete checkout.

```sh
set -eu
./gradlew test --continue -PcontrolPlaneModules=all
./gradlew releaseChecks -PcontrolPlaneModules=all
for case_name in core core-absent async-only sync-only queues fork container k8s containerd \
    config-only forecast-only peers-only offload-only offload-peers offload-forecast direct-selection; do
  python3 scripts/verify-java-selection.py "$case_name"
done
for name in cli-core cli-admin cli-offload; do
  ./gradlew assembleRecipeCli -Precipe="recipes/$name.yaml"
done
python3 scripts/verify-recipe-cli.py
./gradlew :control-plane:bootJar -PcontrolPlaneModules=none
app=platform/control-plane/app
docker build -f "$app/Dockerfile" -t nanofaas/check-jvm "$app"
docker build -f "$app/Dockerfile.from-source" --build-arg NANOFAAS_CONTROL_PLANE_MODULES=none -t nanofaas/check-source .
helm lint deploy/helm/nanofaas
helm template base deploy/helm/nanofaas
helm template queues deploy/helm/nanofaas --set controlPlane.scheduler.strategy=shared-queue
./gradlew :control-plane:nativeCompile -PcontrolPlaneModules=all -PnativeBuildMemory=9g -PnativeParallelism=4
scripts/assert-native-executable.sh "$app/build/native/nativeCompile/control-plane"
python3 scripts/assert-native-api-errors.py "$app/build/native/nativeCompile/control-plane"
```

The full local native build exhausted a 4 GiB heap. The command above uses
the larger heap for this verification only. The release probe now checks the
shutdown log as well as the HTTP 400 and 404 bodies. Spring AOT uses the
declared bean return type to register the timer's `stop()` method.

Local image and chart checks do not provision a Kubernetes cluster. Live
deployment and NanoLab scenarios require a separate environment.
