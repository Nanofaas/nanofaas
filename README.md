# NanoFaaS platform candidate

This repository assembles components from the revisions in [bom.yaml](bom.yaml).
The Gradle plugin resolves each selection and verifies its output. Component
builds still live in the server and catalog repositories.

This is an unpublished development candidate. The target Git URLs in the BOM
are reserved for the migration. See [migration notes](docs/migration.md) for
the local setup and release gates.

Use Linux with JDK 25, Rust 1.100.1, Python 3.12+, uv, Git and Docker.
Follow the [temporary Git setup](docs/migration.md#local-validation) to fetch
both control planes under their current names. The SDK and function
catalogs are already available at their BOM URLs.
Gradle resolves plugin `0.1.10` from the Plugin Portal. For local plugin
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

Point `SDK_REPO` at a clean SDK clone at the BOM revision. Run the recipe
loop in a shell with both Gradle properties below. The Java settings build
otherwise downloads an SDK inside the verified checkout and the next
recipe rejects the added files. Use a fresh platform checkout if an
earlier run already populated that cache. See [Java #397](https://github.com/Nanofaas/nanofaas/issues/397).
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
for name in core-java core-rust forecasting-p2p-java forecasting-p2p-rust local-demo local-demo-rust
do
  ./gradlew assembleRecipe -Precipe="recipes/$name.yaml" || exit 1
done
uv run --no-project --with pytest --with pyyaml pytest -q tests/assembly.py
```

The two core recipes build the server and its CLI without optional modules.
The forecasting-p2p pair selects only forecasting and P2P discovery.
The legacy demo recipes build a server with the asynchronous queue and local
container provider plus Java Lite and Python implementations of word-stats.
Use a dedicated Docker environment with the demo tags available. Assembly
writes `build/recipes/<name>/distribution.json` and does not publish images.

The checks in `tests/assembly.py` require a clean platform checkout and the
core and demo reports from the same commit, with the local images still available.
They verify artifact bytes, component identities and image IDs. API and
behavioral compatibility require separate checks.

## Java release profiles

The three [v3 profiles](recipes/release) share the platform BOM.
Run Gradle from this checkout on a native Linux Docker worker. Use
`amd64` and `arm64` workers separately. Validation can check both targets
on the same machine. The candidate plugin with static SDK services and
architecture verification is required. The published 0.1.10 lacks these
features. Set `PLUGIN_REPO` to the candidate source directory and export the
SDK properties above until the Java pin includes the external cache fix.

```sh
arch=arm64
flavor=jvm
tag=v0.24.0-$arch-$flavor
if [ "$flavor" = default ]; then tag=v0.24.0-$arch; fi
set -- "-PnanofaasPluginDir=${PLUGIN_REPO:?}" "-Precipe=recipes/release/$flavor.yaml" \
    "-PrecipeArchitecture=$arch" "-PrecipeTag=$tag" \
    "-PrecipeRegistry=127.0.0.1:5000/nanofaas"
./gradlew validateRecipe "$@" && ./gradlew assembleRecipe "$@"
```

The tag uses the Java version in the BOM. The profiles select 33 images
for `default`, 9 for `jvm` and 12 for `native`. The default group includes
one SDK watchdog and a file-only server. Check
`build/recipes-by-architecture/<arch>/release-<flavor>/distribution.json` for component
sources and local image IDs. Use a fresh output and unused tags for each
trial. These tasks do not publish images or require NanoLab.

## Conformance and deployment

Run the platform tests from the repository root with Helm on PATH. The
[chart instructions](deploy/helm/nanofaas/README.md) describe the two
additional Rust binaries for the four live configuration checks. Set
`NANOFAAS_REQUIRE_RUST_HELM_ARTIFACTS=1` to fail when these are absent.
Use clean Java, Rust and SDK checkouts at their BOM revisions. The Java
dispatcher test uses the SDK checkout for the server protocol libraries.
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
