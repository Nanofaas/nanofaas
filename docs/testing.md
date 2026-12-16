# Testing

Run Java tests with `./gradlew test`. Run the nanolab workspace tests from the
separate [nanolab](https://github.com/miciav/nanolab) checkout:

```bash
cd ../nanolab && uv run --locked --all-packages --all-groups pytest -c packages/nanolab/pyproject.toml packages/nanolab/tests
```

Plan tests do not need Docker or a VM:

```bash
export NANOFAAS_ROOT="$(pwd)"
cd ../nanolab
./nanolab.sh plan packages/nanolab/scenarios-v2/deployment-lifecycle-container.yaml
./nanolab.sh plan packages/nanolab/scenarios-v2/deployment-lifecycle-k8s.yaml \
  --environment packages/nanolab/environments/multipass.yaml
./nanolab.sh plan packages/nanolab/scenarios-v2/persistent-recovery-container.yaml
./nanolab.sh plan packages/nanolab/scenarios-v2/persistent-recovery-k8s.yaml \
  --environment packages/nanolab/environments/multipass.yaml
./nanolab.sh plan packages/nanolab/scenarios-v2/loadtest.yaml \
  --environment packages/nanolab/environments/external.yaml.example
```

Actual container validation needs Docker. With `--provision`, Kubernetes validation
can prepare Multipass, Azure, or Proxmox VMs; an external SSH host remains
user-managed. Load tests additionally need provider credentials and network access.
Managed VMs are deleted after the run unless `--keep` is set.

The lifecycle scenarios deliberately start clean and remove state at teardown.
The persistent-recovery scenarios keep it only across their internal
control-plane restart, where they verify function adoption and replica recovery;
they then use the same normal teardown.

Use `--only`, `--from`, and `--until` to isolate tasks. Use `--keep` only when infrastructure must remain available for investigation.

## Java recipe verification

Run `./gradlew -Precipe=recipes/cli-admin.yaml verifyRecipeModules` to verify
server recipe evidence. The server includes the scheduler library and its five
adapters only when a selected module can supply a strategy. A selected external
module can declare `providesStrategy=true` or `providesStrategy=false` in
`scheduler.properties` beside `module.properties`. Older external modules
without the file retain the engine. Disabling a queue at runtime leaves the
compiled product unchanged.

For products with the engine, Gradle requires a successful test case from every
scheduler suite included in the recipe's test source set during that invocation.
It checks that the pending-work and architecture suites are present. The
conformance, model and switch-race suites are also required when both internal
queue projects are selected. Cached reports and skipped suites cannot satisfy
verification.

For focused development, run `./gradlew :scheduler:test --tests '*PendingWorkStoreTest'`
as a separate invocation. Server verification rejects method, class and file
filters on the scheduler task. `assembleRecipeCli` runs the CLI verification
path independently. Run `python3 scripts/verify-java-selection.py queues` to
exercise full assembly and the scheduler verification failure cases.
The `core` case inspects the bootJar and starts it against a local HTTP stub
to verify direct retries and rejection of enqueue requests. The `fork` case
switches strategy declarations without cleaning between builds.

## Echo fixtures

Unit tests, control-plane integration tests and isolated microbenchmarks can
inject `EchoDispatcher` from the test source set. It returns the input in
memory and does not add a public execution mode. Keep end-to-end performance
measurements on the normal HTTP path with a real worker such as `warm-echo`.
Neither `LOCAL` nor `ECHO` is a valid registration value.

## Mixed Linux distribution

Run **Mixed Linux distribution** from GitHub Actions with the full lowercase
Rust commit SHA. The workflow uses the Java commit selected for dispatch and
the published Gradle plugin pinned in `gradle.properties`. To compare a
candidate against that release, supply its full lowercase commit SHA in
`plugin_sha`. This adds a second run of the same schema-v2 recipe on a
separate Ubuntu runner with its own local Docker daemon.

For a local run, start in the Java checkout on Linux with Java 25, Helm,
Python 3.12 or newer, PyYAML, and a dedicated local Docker daemon. Set `R` to the
pinned Rust checkout and
`TEST_DOCKER_SOCKET` to the daemon's absolute Unix socket path. The Rust
checkout selects its own toolchain. Prepare the locally available probe image,
then run the published plugin lane.

```bash
unset DOCKER_CONTEXT
export DOCKER_HOST="unix://$TEST_DOCKER_SOCKET"
docker pull python:3.12-alpine
./gradlew assembleRecipe -Precipe="$R/recipes/gradle/local-demo-rust.yaml" -PnanofaasRustDir="$R"
python3 scripts/test-mixed-distribution.py --rust-root "$R" \
  --distribution build/recipes/local-demo-rust/distribution.json > build/mixed-published.json
```

Save the published lane's `distribution.json` and `control-plane/artifact-manifest.json`
before the next assembly regenerates the directory. For the optional candidate run,
set `P` to the pinned plugin checkout, add `-PnanofaasGradlePluginDir="$P"` to `assembleRecipe` and `--plugin-root "$P"`
to the Python command, and write its result to `build/mixed-candidate.json`.

The harness checks all three local image IDs, verifies the staged Rust manifest
and the executable copied from the running container, and starts the control
plane with the rendered chart arguments, environment, UID, GID and registry
mount. A second container probes the API and both management endpoints over
an isolated Docker network. The default configuration accepts a 153-byte
invocation and rejects a body above its configured limit. The override uses
ports 18080 and 18081 and rejects the same 153-byte invocation with HTTP 413
under the 128-byte limit. The harness uses an EXTERNAL function served by the probe,
recreates the container with its original catalog volume, and checks that the
function still responds. The existing catalog remains readable on a read-only
mount, where a new registration returns HTTP 503 and leaves the catalog bytes
unchanged.

The published lane also builds verified core and two-queue artifacts for the
Helm `--dump-config` tests. It checks the standalone core archive through
`sh scripts/test-core-image-local.sh "$TEST_DOCKER_SOCKET" "$RUST_CORE_DIR"` from
the Rust checkout. The archive smoke test and the Gradle mixed distribution
produce separate evidence.

Use the uploaded `distribution.json`, `mixed-manifest.json`, and
`docker-result.json` as evidence for a NanoLab run. The Docker result includes
checkout revisions, the recipe and artifact digests, the probe and ingress
outcomes, and catalog persistence checks. Kubernetes validation remains open
until the same distribution is verified in a prepared NanoLab environment.
Record that result separately with the deployed image identity, health probes,
and persistence outcome.

## Unused Java code before pushing

Run the focused PMD checks on authored production Java sources:

```bash
./gradlew deadCode -PcontrolPlaneModules=all
```

`deadCode` covers all Java subprojects, including optional modules. The external
[Gradle plugin](gradle-plugin.md) has its own `pmdMain` task in its repository. It checks unused private methods and fields, local
variables, private method/constructor parameters, and assignments whose values
are never read. Test sources and generated sources under `build/` are excluded.
The normal command reports findings without failing. Tool, parsing, compilation,
and dependency-resolution errors fail the command in both modes; the XML report
is checked for processing/configuration errors to catch incomplete analysis.
To fail on findings:

```bash
./gradlew deadCode -PcontrolPlaneModules=all -PdeadCodeStrict=true --continue
```

`--continue` lets independent modules finish and produce reports even if another
module has findings. Reports are written to each project's
`build/reports/pmd/main.html` and `main.xml`, with findings also printed to the
console. For a quicker check of a single module, use `./gradlew :common:pmdMain`;
the same strict flag applies. PMD is opt-in and is not added to `check`, `build`,
or the mandatory release gate. No Git hook is installed.

Use Java 25 and the same dependencies as a normal build: Gradle compiles sources
and resolves their classpaths for PMD's type analysis. The full inventory includes
the containerd provider, whose published libraries resolve from Maven Central
without credentials. For a build from the recorded source revisions, bootstrap
the libraries as described in the [containerd guide](deployment-containerd.md#build-from-reviewed-source-revisions).
If they were staged locally, add
`-PcontainerdMavenLocal=true -Dmaven.repo.local="$PWD/.gradle/containerd-m2"`.
Subsequent runs reuse Gradle's up-to-date checks and PMD's incremental analysis.

Findings are candidates for review, not proof that a declaration can be deleted.
PMD does not identify unused public classes or methods across the whole project.
Reflection and framework entry points require review; PMD's defaults skip
annotated private fields/classes and standard lifecycle methods, which also means
some unused declarations will not be reported. For an intentional reflective use,
add a narrow `@SuppressWarnings("PMD.UnusedPrivateMethod")` (or the corresponding
rule name) with a comment explaining the caller. The selected rules live in
`config/pmd/dead-code.xml`; the pinned version lives in `gradle.properties`.

For unused public classes and methods, run the separate ProGuard reachability
report:

```bash
./gradlew deadCodePublic -PcontrolPlaneModules=all
```

This analyzes the compiled production classes of all Java subprojects together,
so a call from a different module counts as a use. Test classes and the included
Gradle plugin build are outside this application analysis. Main methods,
Spring components and annotated callbacks, Jackson binding members, Picocli
commands, and providers listed in `META-INF/services` or Spring `.imports` files
are preserved. Public/protected SDK APIs and function handlers are entry points
because callers can live outside this repository. Rules are in
`config/proguard/dead-code-public.pro`; ProGuard's version is pinned in
`gradle.properties`. External dependencies are resolved into one common
classpath by Gradle to avoid selecting between duplicate library versions by
JAR order.

Reports are under the root `build/reports/dead-code-public/`:

- `unused.txt`: candidate classes and members, including public methods.
- `entry-points.txt`: symbols preserved explicitly by keep rules.
- `effective.pro`: the complete ProGuard configuration, for investigating a finding.

The command only writes reports: it does not produce a shrunk JAR or modify
compiled classes. Findings do not fail the task; compilation, resolution, and
analysis errors do. It is opt-in and is not attached to `check`, `build`, or Git
hooks. Gradle reuses the report when its inputs have not changed.

This is a conservative analysis of the combined application, not proof that a
symbol can be deleted. Reviewed test hooks, inlined constants, utility
constructors, API/SPI contracts and reflective callbacks are preserved by exact
rules in `config/proguard/reviewed-usage.pro`. Each group documents why it is
retained; new members of the same classes remain eligible for reporting. Add a
specific class/member rule with its reason and caller when a finding is reviewed
and intentionally retained. Remove or update the rule when that use disappears
or the signature changes. Both rule files are Gradle inputs, so editing either
invalidates the cached report. Java `@SuppressWarnings("unused")` alone cannot
suppress this bytecode analysis: that annotation is not retained in class files.

Keep rules deliberately hide some unused SDK, DTO, and framework members. Custom
reflection, custom Spring stereotypes, or named lifecycle methods need explicit
keep rules. Review candidates against the source and tests before removal. To run
both checks before pushing:

```bash
./gradlew deadCode deadCodePublic -PcontrolPlaneModules=all -PdeadCodeStrict=true --continue
```

For dependency usage, the existing dependency-analysis plugin provides a separate
check:

```bash
./gradlew buildHealth -PcontrolPlaneModules=all
```

This produces `build/reports/dependency-analysis/build-health-report.txt`. Its
advice also needs review for runtime dependencies loaded by frameworks.

## Watchdog

The watchdog has Rust unit tests and local integration tests for HTTP, STDIO, FILE, callback, metrics, and warm lifecycle behavior. They require Rust, Python 3, `jq`, `curl`, and `nc`; Docker and a VM are not required.

```bash
cargo test --manifest-path runtimes/watchdog/Cargo.toml
bash runtimes/watchdog/test-local.sh

# Focused suites while debugging
bash runtimes/watchdog/test-local.sh --http
bash runtimes/watchdog/test-local.sh --stdio
bash runtimes/watchdog/test-local.sh --file
bash runtimes/watchdog/test-local.sh --callback
```

## Mandatory release checks

CI exposes the aggregate `release-gate` status. It succeeds only when every
verification job succeeds; cancelled, skipped and failed jobs block the gate.
Repository administrators must select **release-gate** in the branch protection
or ruleset's required status checks. Adding a workflow does not configure branch
protection by itself.

Run these checks from a clean checkout. Use Java 25 for the Gradle launcher as
well as its toolchain; the included Gradle plugin requires it. The complete module
composition also requires the pinned containerd dependencies: follow the
bootstrap steps in `.github/workflows/gitops.yml` and set
`-PcontainerdMavenLocal=true` when using the locally built artifacts.

| Check | Command (repository root unless indicated) | Requirements | Reports |
| --- | --- | --- | --- |
| Versions and static analysis | `./gradlew releaseChecks -PcontrolPlaneModules=all --continue` | Java 25, pinned containerd artifacts | `**/build/reports/spotbugs/` |
| Java and included build | `./gradlew test --continue` | Java 25, Docker for integration tests | `**/build/test-results/test/` |
| P2P composition | `./gradlew :control-plane-modules:p2p-discovery:test -PcontrolPlaneModules=all` | Same Java prerequisites | Gradle XML |
| Core-only API | `./gradlew :control-plane:test -PcontrolPlaneModules=none --tests '*CoreOnlyApiTest' --tests '*P07ConfiguredHttpCalibrationTest'` | Java 25 | Gradle XML |
| Async queue | `./gradlew :control-plane-modules:concurrency-control:test -PcontrolPlaneModules=async-queue,concurrency-control,forecasting,runtime-config` | Java 25 | Gradle XML |
| Sync queue | `./gradlew :control-plane-modules:concurrency-control:test :control-plane-modules:sync-queue:test -PcontrolPlaneModules=sync-queue,concurrency-control,forecasting,runtime-config` | Java 25 | Gradle XML |
| Scripts and payload corpora | `uv run --python 3.12 --with pytest --with pyyaml python -m pytest scripts/tests functions/test-data sdks/runtime-contract -ra --junitxml=build/test-results/tools.xml` | uv, Python 3.12, Helm, Node, Bash | XML and skip summary |
| Scaffolder | `uv run --python 3.12 --project tools/fn-init --group dev python -m pytest tools/fn-init/tests -ra --junitxml=build/test-results/scaffolder.xml` | uv, Python 3.12; fn-init's declared dependencies | XML and skip summary |

The SDK and watchdog jobs retain their language-specific tests. The native job
retains the pinned GraalVM build and executable-artifact assertion. Python tooling
checks run locally without provisioning infrastructure; NanoLab owns actual
campaign and VM execution. When #240 transfers experiments, transfer their gate
to NanoLab and update the commands together.

SpotBugs failures are blocking. `config/spotbugs/exclude.xml` contains narrowly
scoped, documented false positives. Any temporary debt baseline must identify the
exact bug/class/method and a follow-up; new findings must never be hidden by a
package-wide filter or `ignoreFailures`. Error Prone remains advisory in this
increment. Reports and `-ra` expose skipped tests; a successful aggregate status
is not evidence that a deliberately conditional test ran in every composition.

The native job bootstraps the same pinned containerd dependencies before compilation, asserts executable kind and runs `python3 scripts/assert-native-api-errors.py platform/control-plane/app/build/native/nativeCompile/control-plane`. This launches the real binary and checks missing-function 404 and registration-validation 400 bodies over HTTP, with finite startup and cleanup deadlines. It requires no benchmark framework at runtime or in CI.

`releaseChecks` analyzes the full project graph, including optional modules, even when a control-plane test selects `none`. Use the complete-composition dependency bootstrap for this gate; module flags select application composition, not a reduced static-analysis inventory. Java corpus files and their validator are explicit Gradle test inputs, so fixture-only edits rerun conformance tests.

The reproducible reference environment is Linux, Node 24, Go 1.24 and Java 25. macOS's IPv4/IPv6 bind semantics can invalidate the Go bind-failure test; host-built native recipe tests require Linux. Node 26 also changes the existing shutdown test behavior. Run the exact CI toolchains/container environment before classifying these as production regressions; do not suppress the tests. Runtime conformance differences and the Java-lite TCP ingress gap are listed in the [runtime contract](../sdks/runtime-contract/README.md).

The tool gate installs k6 2.3.0 from its pinned Grafana release with SHA-256 verification. The benchmark semantic-threshold test executes `k6 inspect` and requires the actual binary; it is not skipped when the dependency is absent.

Before the scaffolder suite, the tool gate selects the Rust toolchain and fetches the SDK's locked dependencies. The generated Rust function test then runs Cargo offline, including on runners with an initially empty registry cache.

## Module boundaries

The composition-level checks classify core, SPI, scheduler and execution-runtime classes by their artifact code source, so shared Java packages and repository directory moves do not weaken the boundary. Run:

```bash
./gradlew :control-plane:test --tests '*CoreArchitecture*' --tests '*ModuleBoundaryArchitectureTest' -PcontrolPlaneModules=all
./gradlew :control-plane:test --tests '*CoreArchitecture*' --tests '*ModuleBoundaryArchitectureTest' -PcontrolPlaneModules=none
```

Optional modules use SPI/API contracts and shared libraries in production. Gradle rejects dependencies on the control plane, scheduler, execution runtime or another optional implementation. Integration tests may use implementations. Every selected module must contribute production subjects; `none` is a valid empty selection. SPI purity checks the SPI artifact's actual types rather than allowing the entire shared `controlplane` package.

`SyncQueueConfiguration` publishes the shared queue strategy, admission policy, settings and metrics. The application wires the engine and storage through `SchedulerConfiguration`. Only a sync build includes `EngineSyncQueueConfiguration`. The [scheduler and runtime tests](architecture/module-boundaries-and-layout.md#scheduling-and-verification) run in their owning projects. Docker and containerd providers retain the shared container deployment runtime. A Gradle project is not necessarily an independent component requiring a separate API artifact.

## Build integration tests

`./gradlew test` also runs the `tools/build-tests` included build. It checks the
real module descriptors and warm-echo AOT behavior against the version of the
external plugin pinned in `gradle.properties`. To run only these checks:

```bash
./gradlew -p tools/build-tests test
```

The plugin's unit and TestKit suite runs in `Nanofaas/nanofaas-gradle-plugin` CI.
Use the [explicit checkout override](gradle-plugin.md) when testing changes to
both repositories before publication. Run builds sequentially when they share
the same plugin checkout, since composite builds write to its build directory.
