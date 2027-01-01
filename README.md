# NanoFaaS platform

This repository assembles components from the revisions in [bom.yaml](bom.yaml).
The Gradle plugin resolves each selection and verifies its output. Component
builds still live in the server and catalog repositories.

Clone the platform in a new directory. Java development and historical
issues are on the [Java control plane repository](https://github.com/Nanofaas/nanofaas-control-plane-java).

```sh
git clone --branch main https://github.com/Nanofaas/nanofaas.git
cd nanofaas
```

Use Linux with JDK 25, Rust 1.100.1, Python 3.12+, uv, Git and Docker.
All four [BOM sources](docs/migration.md#candidate-inputs) are available
directly. Remove any temporary Git URL mappings from the build environment.
See [local validation](docs/migration.md#local-validation) for pinned checkouts.

The platform and both control planes use plugin `0.4.0`. The BOM selects
the Rust checkout. All platform recipes use schema v3. For local plugin
development, use `-PnanofaasPluginDir=/absolute/path` for Gradle and
`--plugin /absolute/path` for the dispatcher. The plugin version must
match `pluginVersion` in the BOM.

Rust verifies the dependency graph offline. Before the first Rust build,
point `RUST_REPO` at a clean checkout of the BOM revision. Fetch the locked
dependencies for the workspace and the separate architecture tool in the
same Linux environment and Cargo home that will run Gradle.

```sh
(
  set -e
  cd "$RUST_REPO"
  cargo fetch --locked
  cargo fetch --locked --manifest-path tools/architecture/Cargo.toml
)
```

Point `SDK_REPO` at a clean SDK clone at the BOM revision. The two Gradle
properties below let Java reuse the same pin as the other components.
With both properties unset, Java caches its pinned SDK under the Gradle
user home. Use a fresh checkout if an older build left a nested SDK in
the Java sources. See [Java #398](https://github.com/Nanofaas/nanofaas-control-plane-java/pull/398).
For recipes with JavaScript functions, use the Node version from the
pinned functions catalog's `.node-version` so SDK archives match the lockfiles.

```sh
set -e
sdk_dir=$(cd "${SDK_REPO:?}" && pwd -P)
sdk_rev=$(uv run --no-project --with pyyaml python -c '
import yaml
print(yaml.safe_load(open("bom.yaml"))["sources"]["sdks"]["rev"])
')
export ORG_GRADLE_PROJECT_nanofaasProtocolSdkDir="$sdk_dir"
export ORG_GRADLE_PROJECT_nanofaasProtocolSdkRevision="$sdk_rev"
./gradlew check
for name in core-java core-rust managed-java managed-rust admin-java admin-rust forecasting-p2p-java forecasting-p2p-rust local-demo local-demo-rust
do
  ./gradlew assembleRecipe -Precipe="recipes/$name.yaml" || exit 1
done
uv run --no-project --with pytest --with pyyaml pytest -q tests/assembly.py
```

The two core recipes build the server and its CLI without optional modules.
The managed pair adds only the local container provider to check the replica routes
with and without a provider. The admin pair enables both queues and runtime configuration.
The forecasting-p2p pair selects only forecasting and P2P discovery.
The demo recipes build a server with the asynchronous queue and local
container provider plus Java Lite and Python implementations of word-stats.
Use a dedicated Docker environment with the demo tags available. Assembly
writes `build/recipes/<name>/distribution.json` and does not publish images.

The checks in `tests/assembly.py` require a clean platform checkout and the
core and demo reports from the same commit, with the local images still available.
They verify artifact bytes, component identities and image IDs. API and
behavioral compatibility require separate checks.

## Local CLI profiles

Build a standalone CLI from the Java or Rust control-plane checkout. Use a
revision that has Gradle v3 recipes. Both repositories own their local
`cli-core`, `cli-admin`, and `cli-offload` profiles. Choose Java for the JVM
CLI or Rust for the Rust CLI and run from that repository:

```sh
./gradlew validateRecipe -Precipe=recipes/cli-admin.yaml
./gradlew assembleRecipeCli -Precipe=recipes/cli-admin.yaml
```

Run mixed distribution assembly from the platform checkout instead. Its
`cli-contract-java` and `cli-contract-rust` recipes include a workload for
cross-implementation checks.

## ARM64 migration sample

On an ARM64 machine with a native Linux ARM64 Docker engine, use the SDK
and Node setup above and a clean checkout. The [test fixture](tests/fixtures/migration-sample.yaml)
selects the file-only Java server, five implementations of `word-stats`
and the SDK watchdog from the default profile. Use a fresh tag for each run.

```sh
tag=migration-arm64-$(git rev-parse --short HEAD)
registry=127.0.0.1:5000/nanofaas
set -- -Precipe=tests/fixtures/migration-sample.yaml -PrecipeArchitecture=arm64 \
  "-PrecipeTag=$tag" "-PrecipeRegistry=$registry"
./gradlew validateRecipe "$@" && ./gradlew assembleRecipe "$@" &&
  uv run --no-project --with pyyaml python scripts/check_release.py arm64 migration-sample \
    --tag "$tag" --registry "$registry"
```

Keep the original report in `build/recipes-by-architecture/arm64/migration-sample/`.
Invoke each function by image ID against the three cases in the pinned
catalog's `functions/word-stats/tests/correctness.json`. Check the standalone
watchdog with a test handler. See the [migration criteria](docs/migration.md#static-java-release-profiles).

## Release profiles

The four [v3 profiles](recipes/release) share the platform BOM.
Run Gradle from this checkout on a native Linux Docker worker. Use
`amd64` and `arm64` workers separately. Validation can check both targets
on the same machine. Use the same SDK and Node setup as above.

```sh
arch=arm64
flavor=jvm
tag=v0.25.0-$arch-$flavor
if [ "$flavor" = default ]; then tag=v0.25.0-$arch; fi
set -- "-Precipe=recipes/release/$flavor.yaml" \
    "-PrecipeArchitecture=$arch" "-PrecipeTag=$tag" \
    "-PrecipeRegistry=127.0.0.1:5000/nanofaas"
./gradlew validateRecipe "$@" && ./gradlew assembleRecipe "$@" &&
  uv run --no-project --with pyyaml python scripts/check_release.py "$arch" "$flavor" \
    --tag "$tag" --registry 127.0.0.1:5000/nanofaas
```

The local qualification tag uses the platform version in the BOM. The profiles select 33 images
for `default`, 9 for `jvm`, 12 for `native` and 2 for `rust` (server and Rust QR).
For `rust`, run `cargo fetch --locked` and
`cargo fetch --locked --manifest-path tools/architecture/Cargo.toml` in the Rust
checkout pinned by the BOM before assembly. The default group includes
one SDK watchdog and a file-only server. Check
`build/recipes-by-architecture/<arch>/release-<flavor>/distribution.json` for component
sources and local image IDs. Use a fresh output and unused tags for each
trial. These tasks do not publish images or require NanoLab.

Run the last command alone to verify an existing local assembly on its
original Docker daemon. Use `--checkout PATH` for a separate clean platform
checkout containing its own outputs. The verifier checks the original Git
revision, selected BOM pins, recipe digest, component and file inventory,
native settings, and Linux image IDs and architectures. It does not rebuild
or pull images. Published images require a separate OCI digest check.

Run [Prepare release](.github/workflows/release-prepare.yml) from main to
calculate the next minor or supply an explicit version. Review the release
plan and merge the generated changes before tagging. The platform records
each published image family in `release/images.yaml` starting with the next
release after 0.25.0. A Java-only release preserves the existing catalog
version and function tags.

Before image publication, require a successful [release qualification](.github/workflows/release-qualification.yml)
on the exact platform revision. It runs on `v*` tags or by manual dispatch.
Eight native jobs check local artifacts and upload their original reports.
The final job compares their identities and combined inventory. To keep the
verified images for promotion, set the Actions variable `RELEASE_IMAGE_RECIPIENT`
to an ASCII-armored GPG public encryption key before tagging. Only runs for
a release tag with this variable export selected images and staged files.
To retry an existing tag with a fixed workflow, dispatch the workflow from
main with `release_tag` set to the tag. Both assembly and verification use
the tagged source. Leave the input empty to check the selected revision.
Use the manual [publication workflow](.github/workflows/release-publish.yml)
from main within one day. It defaults to a plan. The [release guide](docs/release.md)
covers version preparation, promotion, signing, SBOMs and Helm staging.

## Conformance and deployment

See [versioned Helm installs and upgrades](docs/helm-releases.md) for Kubernetes.

Use the [shared log collector](deploy/observability/README.md) and
[rootless containerd launcher](deploy/containerd-rootless/start-control-plane.sh)
with either control plane. Set `NANOFAAS_CONTROL_PLANE_MODE` to `jvm`, `native` or
`rust` and `NANOFAAS_CONTROL_PLANE_ARTIFACT` to an absolute path on the host.
Pass executable arguments individually. Set explicit Rust listen addresses
when the service must be reachable outside the VM.

To render the six resources of a standalone Kubernetes deployment, use a
verified single-platform distribution containing `k8s-deployment-provider`.
The converter selects the server image, runtime and modules. For an external
module supply its capabilities with `--module-capabilities FILE`.

```sh
out=$(mktemp -d)
python3 scripts/helm_values.py "$REPORT" --report-sha256 "$REPORT_SHA256" --output "$out/values.json" &&
  helm template nanofaas deploy/helm/nanofaas -f deploy/helm/values-raw.yaml -f "$out/values.json"
```

This profile uses Recreate, UID/GID 65532 and ephemeral `emptyDir` storage.
It disables demos, the PVC and Prometheus. Adding `--set rbac.nodeImageInventory=true`
creates a ClusterRole and ClusterRoleBinding named `nanofaas-nanofaas-p2p-images`.
Review resource ownership and migrate persistent state before replacing any
existing installation. The regular chart defaults are unchanged.

Run the platform tests from the repository root with Helm on PATH. The
[chart instructions](deploy/helm/nanofaas/README.md) describe the two
additional Rust binaries for the four live configuration checks. Set
`NANOFAAS_REQUIRE_RUST_HELM_ARTIFACTS=1` to fail when these are absent.
Use clean Java, Rust and SDK checkouts at their BOM revisions. The Java
dispatcher test uses the SDK checkout for the server protocol libraries.
The same command checks the invocation classpath and compares the Java
Kubernetes provider's metric names with this checkout's Helm adapter rules.
The Rust test uses the verified core artifact from the Helm checks and a
temporary Python environment. Both check source revisions before and after
execution. Set `RUST_CORE_DIR` to the artifact directory containing
`artifact-manifest.json` and `nanofaas-control-plane`.

```sh
uv run --no-project --with pytest --with pyyaml pytest -q tests scripts/tests
uv run --no-project --with pyyaml python scripts/run_dispatcher.py "$JAVA_REPO" "$SDK_REPO"
uv run --no-project --with pyyaml python scripts/run_rust_sdk.py "$RUST_REPO" "$SDK_REPO" "$RUST_CORE_DIR"
helm lint deploy/helm/nanofaas
helm template demo deploy/helm/nanofaas >/dev/null
docker compose -f deploy/compose/compose.yaml config --quiet
```

After assembly, use an isolated Linux environment with only loopback, a
writable build directory and ports 8080 and 8081 free. The Java P2P
transport resolves the local hostname during startup. When using Docker,
set `--network none --hostname localhost` so it resolves over loopback.
Use the base commit’s BOM to detect removed or replaced pairs. For the
first local bootstrap, use the candidate BOM as the baseline. Only run
trusted builds.

```sh
uv run --no-project --with pyyaml python scripts/run_profiles.py --previous-bom "$PREVIOUS_BOM"
```

Platform BOM runs three parallel Linux AMD64 jobs. Deployment checks Helm and
both dispatchers. Demos test Compose and the Docker provider. Profiles builds
every declared Java/Rust pair and checks it against the previous BOM. All
three jobs must succeed. Native and ARM64 qualification runs separately on
release tags and manual requests.

The runner verifies artifact hashes, runs each declared server and CLI,
checks the selected admin APIs with their switches off and on,
and writes fresh reports under `build/profiles`. A nonzero exit blocks
promotion. See [current findings](docs/migration.md).

For a local EXTERNAL invocation with Docker Compose, first verify all four
assembly reports. Have a Python 3.12+ image available locally and supply its
name with `--probe`. The smoke test uses an internal network, no published
ports and no host socket. The Rust container provider uses a read-only
inventory fixture. Each test removes its own project and temporary volume.

```sh
for recipe in local-demo local-demo-rust
do
  uv run --no-project --with pyyaml python scripts/smoke_compose.py \
    "build/recipes/$recipe/distribution.json" --probe python:3.12-alpine || exit 1
done
```

The separate Linux managed-provider check in `scripts/test-mixed-distribution.py`
requires a dedicated Docker daemon. The regular [Compose deployment](deploy/compose/README.md)
mounts a host socket and is intended for trusted hosts only.

## NanoLab CLI profiles

Assemble both profiles from the same commit, in the same Docker builder
and on the execution host. For these local checks only, suppress BuildKit's
per-build default attestations. Docker Desktop can otherwise give identical
single-platform manifests different index IDs. Keep release attestations
enabled. If the function image IDs still differ, investigate before running
a comparison.

```sh
for role in java rust
do
  BUILDX_NO_DEFAULT_ATTESTATIONS=1 ./gradlew \
    assembleRecipe -Precipe="recipes/cli-contract-$role.yaml" || exit 1
done
```

Use the two reports with NanoLab's `cli-contract-container.yaml`. The
server and CLI are local artifacts, and the function is a Docker image.
The first comparison uses the Java report as the explicit CLI reference
on Rust. These scenarios remain manual and outside platform CI.

## Adopt a published SDK

Use `scripts/adopt_sdk.py` from this platform checkout. The last checkout
argument selects the update. Each command previews the changes. Repeat it
with `--apply` to write only to that last checkout. Review the diff, run
the repository checks, commit, open a PR and wait for a green merge before
advancing. The script never commits, pushes, tags or merges.

Use clean clones with canonical HTTPS origins and no URL rewrites. Set
`VERSION` to the published version without `v`. Check out the SDK at its
release commit. Both lightweight tags (`vX.Y.Z` and `sdks/go/vX.Y.Z`)
must point there. Set the other variables to checkout paths at the current
remote `main`. Create a topic branch for each target, then refresh it to
the merged `main` before the next step. For functions initialize the SDK
submodule, install the catalog toolchains and select Node from `.node-version`.

```bash
adopt() { uv run --no-project --with pyyaml python scripts/adopt_sdk.py "$VERSION" "$SDK" "$FUNCTIONS" "$@"; }

adopt                                        # Preview the catalog updater
adopt "$JAVA"                                # Protocol SDK and one-shot workload
adopt "$JAVA" "$RUST"                        # Same workload on Rust
adopt "$JAVA" "$RUST" "$PLATFORM"            # All four BOM revisions
adopt "$JAVA" "$RUST" "$PLATFORM" "$NANOLAB" # NanoLab CI and README
```

For example, `adopt "$JAVA" --apply` requires a merged functions checkout
whose SDK gitlink and deployment manifests agree with the release. Later
steps verify each previous consumer before preparing the next patch.
The script checks Git references and file contents. Verify CI separately.

### Public core contract

Run against a disposable control plane on the same host. The server must
be able to reach the temporary loopback HTTP echo service. For a remote
server supply `--upstream-url` pointing to an equivalent controlled echo.

```sh
python3 scripts/core_contract.py --base-url http://127.0.0.1:8080 \
  --target-revision "$CONTROL_PLANE_SHA" --output core-result.json
```

Use a new output file and the full Git SHA of the running server. The
runner creates a unique name, checks absence and registration, repeats the
registration, invokes EXTERNAL, verifies valid and invalid timeout patches,
then deletes its own registration and checks absence again. It performs no
retries and sets maxRetries to zero. Generated execution IDs and timestamps
are excluded from matching. Status, error code, function marker, content
type and payload are matched exactly where applicable. A missing capability
fails the run. The report identifies the suite by source SHA-256.

The same cases run inside `run_profiles.py`. Platform maintainers review
changes to these expectations with both control-plane owners. Module,
CLI and OpenAPI checks remain in the platform matrix. NanoLab owns target
setup and evidence collection. SDK and packaging tests stay with their
catalogs. Keep one versioned source here while evaluating the pilot.

## Gradle dependencies in platform CI

The BOM workflow resolves the platform plugin and the pinned Java and SDK
dependencies before the six workers start. Only the plan job saves the
wrapper and module caches. The key covers the BOM, Gradle inputs, workflow,
runner architecture and JDK. A previous cache can seed preparation, but
each worker must restore the exact prepared key.

Java's `all` selection uses Kubernetes. A separate resolution includes the
Docker provider for the managed profile and local demo. Preparation retries
once on HTTP 429. New artifacts, platform-specific tools and the initial
cache population can still require network access. No build outputs or
Gradle user configuration are shared.
