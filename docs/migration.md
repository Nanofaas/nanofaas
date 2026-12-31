# Migration status

Follow the [cutover runbook](cutover.md) for repository identities, checkout
migration and the [manual recovery procedure](#manual-recovery).

The platform uses [main](https://github.com/Nanofaas/nanofaas/tree/main)
in `Nanofaas/nanofaas` (ID 1499351215). The Java control plane and its
historical links belong to `Nanofaas/nanofaas-control-plane-java`
(ID 1141798325).
The [Java retirement audit](java-retirement.md#current-ownership) maps each
component to its owner. Helm and Compose now live only in the platform.
For current builds use the [BOM](../bom.yaml) and [checkout instructions](../README.md).
Dated results below describe their original commits and architectures.

## Canonical source verification on 2026-12-19

A clean clone of platform `73bca0c2` passed the seven migration tests and
`python3 scripts/check_migration.py sources` for all four repositories.
The [full platform run](https://github.com/Nanofaas/nanofaas/actions/runs/50468426665)
assembled six recipes and checked 14 components against the BOM. Both
demos and the provider passed. The four reports agreed across Java and
Rust on modules, HTTP, CLI and structural OpenAPI for `core` (5 paths) and
`forecasting-p2p` (13 paths). The [main run](https://github.com/Nanofaas/nanofaas/actions/runs/50471835810)
verified the merge tree and reused those checks.

[Java #408](https://github.com/Nanofaas/nanofaas-control-plane-java/pull/408)
updated mixed builds and image sources. [NanoLab #131](https://github.com/Nanofaas/nanolab/pull/131)
updated the Java checkout and one-shot provenance. The [NanoLab main run](https://github.com/Nanofaas/nanolab/actions/runs/50471831001)
passed the CLI smoke test and offline recipe checks while retaining the
historical Java pin. These checks do not qualify release images.

### Rootless containerd on 2026-12-19

[NanoLab `b896ebcf`](https://github.com/Nanofaas/nanolab/commit/b896ebcfdc933a85f357119b649e74decdf747f0)
ran `deployment-lifecycle-containerd.yaml` once against a clean platform
checkout at `73bca0c2` on an isolated ARM64 Multipass VM. The source patch
was empty. The distribution used the [previous inputs](#inputs-before-sdk-0241)
and the VM's loopback registry. All 16 workflow steps and seven provisioning
and cleanup steps passed. The VM was removed.

The seven distributed files matched their recorded SHA-256 values. The
three containerd and CNI dependencies in the server JAR matched the staged
Maven files. Runtime metadata identified Java `f244bcd3` with
`build-metadata` and `containerd-deployment-provider`. The invocation
succeeded and the replica matched the published `word-stats-java` image.
The OCI spec reported CPU quota 200000, period 100000 and memory limit
536870912 bytes.

| Evidence | SHA-256 |
| --- | --- |
| Distribution report | `d95a7139da6ec5546151de215d7a466aa0e34c9739ac072898df467378fa194c` |
| Function image in the temporary registry | `0b3d358ef14ae4f46838db0151ad022f1304b0069c5c55f4c758396955e4539d` |

## Candidate inputs

Use [bom.yaml](../bom.yaml) for exact revisions. The SDK and Java server
versions are independent. The server and image tags for this candidate use 0.25.0.

The platform and both control planes use
[plugin 0.4.0](https://plugins.gradle.org/plugin/io.github.nanofaas.build/0.4.0)
from the [v0.4.0 tag](https://github.com/Nanofaas/nanofaas-gradle-plugin/tree/v0.4.0).
Platform builds pass the BOM plugin version to the pinned functions catalog.
Use the published plugin when checking this combination. A local plugin
override can hide a version mismatch between the catalog and the BOM.

The functions catalog pins the SDK 0.25.1 revision from the BOM. Both control
planes pin the same catalog for one-shot workloads. Gradle reads the v3
recipes and passes explicit module selectors to Rust for the server and CLI.
Recheck the current BOM before publishing images. The 0.1.13 checks
covered all 108 image references across six AMD64 and ARM64 selections
and cannot qualify new image digests.

### Upgrade checks for plugin 0.4.0

- Compare both pinned module catalogs with `scripts/compare_modules.py`.
  Both hosts declare `cli` in `module.properties`. Only Java modules with
  `cli=true` supply a `cli.properties` command or extension.
- Use the Java `:protocol` project for the dispatcher contract and the Rust
  `tools/xtask` location for recipe builds.

### Upgrade checks for plugin 0.3.0

- Keep the server pins together with the plugin version. Image builds use
  `packaging/Dockerfile.jvm`, `packaging/Dockerfile.native` or
  `packaging/Dockerfile.rust` from the selected checkout.
- Verify the Rust default command and its embedded JSON file on the build
  daemon with `pytest -q tests/assembly.py -k test_rust_recipe_image_arguments`.

### Upgrade checks for plugin 0.2.1 and SDK 0.25.0

- Set `nanofaasRole` in each build. Use fresh output directories when an old
  distribution report cannot establish ownership. Only v2 reports qualify.
- Regenerate function locks with the [SDK update procedure](../README.md).
  Use `NANOFAAS_BODY_READ_TIMEOUT` and `NANOFAAS_SHUTDOWN_TIMEOUT` in
  milliseconds. Python modules must register a handler on import.
- Back up function catalogs. Check explicit `timeoutMs` values are between
  1 and 300000. Remove derived `requestWithinLimit` fields. Recreate Docker
  deployments with unhashed names and retire old Rust containerd ownership
  records using the previous release before switching servers.
- Rebuild Java extensions against the staged runtime configuration interfaces
  and the optional routing decision. Verify the pair using the core contract
  before moving NanoLab to the new platform revision.

### SDK 0.24.1 adoption before plugin 0.1.13

- [SDK #5](https://github.com/Nanofaas/nanofaas-sdks/pull/5) released
  `v0.24.1` and `sdks/go/v0.24.1` at `6645401`. The watchdog now
  identifies the SDK repository as its source.
- [Functions #11](https://github.com/Nanofaas/nanofaas-functions/pull/11)
  pins the same commit in its gitlink and all 43 deployment manifests.
  Run `python3 -m scripts.update_sdk VERSION` in the functions checkout
  for future SDK updates. Commit the generated locks with the pins.
- [Java #411](https://github.com/Nanofaas/nanofaas-control-plane-java/pull/411)
  uses this SDK for standalone builds and functions `89227ac` in CI.
- [Rust #30](https://github.com/Nanofaas/nanofaas-control-plane-rust/pull/30)
  preserves Java issue links on the renamed host. The server, CLI and
  build sources match the previous Rust pin.

On 2026-12-19 the canonical repository and commit checks passed for all
four inputs. Gradle validation of the six AMD64 and ARM64 profiles with
Node 24.22.3 matched all 108 previous image references, SDK selections,
build modes and builder distributions. Dispatcher, classpath and Helm
adapter checks passed with the updated Java and SDK checkouts. Existing
image digests and the containerd report belong to the earlier builds.

### Inputs before SDK 0.24.1

| Role | Repository after migration | Revision | Version |
| --- | --- | --- | --- |
| Java | nanofaas-control-plane-java | f244bcd3c10b962ec2f44bd7d80959985a26aad7 | 0.24.0 |
| Rust | nanofaas-control-plane-rust | 4c37e34403c06754019f13629ca1c7bc5d29bf14 | 0.1.0 |
| SDKs | nanofaas-sdks | 392fd9213c0556d3888fd80d18b9914336bc5f67 | 0.24.0 |
| Functions | nanofaas-functions | 77ec3325b805a80e6a24e80a2c2ab2df5d7472c2 | 0.1.0 |
| Platform Gradle plugin | nanofaas-gradle-plugin | 767ee8ca5a784a521881a6d2c727f6f7d9a4c35c | 0.1.12 |

The platform uses [plugin #16](https://github.com/Nanofaas/nanofaas-gradle-plugin/pull/16)
to pass `-PcontainerdMavenLocal=true` and `-Dmaven.repo.local=/absolute/path`
to Java builds that select the built-in containerd provider. The function
build uses its own repository settings. It reads the platform BOM and
checks the plugin version. Update the [functions pin](https://github.com/Nanofaas/nanofaas-functions/pull/9)
alongside the [platform plugin version](https://github.com/Nanofaas/nanofaas-gradle-plugin/pull/17).
Test with the published plugin. A local plugin checkout overrides both
versions and can hide a mismatch.

The [tag workflow](https://github.com/Nanofaas/nanofaas-gradle-plugin/actions/runs/50386867258)
published [0.1.12](https://plugins.gradle.org/plugin/io.github.nanofaas.build/0.1.12).
With a fresh Gradle cache and an empty local Maven repository, the smoke
project resolved the marker and implementation from the Portal. The JAR
matched the isolated build with SHA-256
`2ced602d6ae59f7bd2db21803591628989f96f4960dbfec2370ff62ee7d37dd3`.
The [NanoLab containerd check](https://github.com/Nanofaas/nanolab/issues/129)
passed with the [canonical sources](#rootless-containerd-on-2026-12-19).

The six release selections with Node 24.22.3 on the [functions PR](https://github.com/Nanofaas/nanofaas-functions/pull/9)
matched all 108 expected references, SDKs and build modes across AMD64 and
ARM64. The merged tree matched the tested tree. Existing image reports
record the previous functions revision and plugin. Recheck provenance
before reusing any of those outputs with the updated BOM.

At that point Java and Rust still used 0.1.11 in their own builds. The components
first adopted 0.1.11 in [Java #399](https://github.com/Nanofaas/nanofaas-control-plane-java/pull/399),
[Rust #28](https://github.com/Nanofaas/nanofaas-control-plane-rust/pull/28) and
[functions #6](https://github.com/Nanofaas/nanofaas-functions/pull/6).
Each merge tree matched its tested PR head. [Java #398](https://github.com/Nanofaas/nanofaas-control-plane-java/pull/398)
moved the default SDK cache outside the verified checkout. The explicit
SDK settings in the [build instructions](../README.md) still allow reuse
of a clean checkout at the BOM revision.

The Linux ARM64 catalog test used the functions merge
`e6eb561ef174fb09ad9b25fff3aebe66c6a1fe3b` with a local plugin build whose JAR
matched the published 0.1.10 checksum
`df55586728ee54d7a9b9b6107ae2719a93eaca8905075693199d48466123e02f`.
All 11 native catalog images passed the executable digest checks and
36 HTTP cases in total. That evidence covers the older local images.
Registry publication and the platform cutover remain separate checks.

The original wrapper, license and seven recipes came from Java. The Rust
demo originated in the Rust repository. The platform owns the v3 demos. The core recipes are new. The BOM declares core and forecasting-p2p pairs. A listed profile is a verification
requirement, not a claim that the pair has passed.

The [SDK CI run](https://github.com/Nanofaas/nanofaas-sdks/actions/runs/49819731001)
passed before tagging. Both `v0.24.0` and `sdks/go/v0.24.0` still resolve to
`392fd92`. Installing `fn-init` from that public commit generated all
seven runtimes with the same SDK source pin.

The [function catalog fix](https://github.com/Nanofaas/nanofaas-functions/pull/1)
pins the Node version used to compress the JavaScript SDK. Select the version
in the function catalog's `.node-version` for JavaScript packaging. The
lockfiles verify the compressed archive, including its gzip representation.

## Static Java release profiles

The inventory baseline is NanoLab `e1d5584bf7d90646e7a5261b90d5a62414a1d34c`
with the BOM from platform commit `b7911bd8a467a6cc719bbabac0d165eeac2e7106`.
Keep the NanoLab commit and its six v2 profiles available for recovery.
The [Gradle instructions](../README.md#java-release-profiles)
use the three static v3 profiles in this repository.

At platform commit `f3615e24adbb7e55e2e876386029652e292bd884`,
`validateRecipe` ran for both AMD64 and ARM64 with
published plugin 0.1.11, the pinned SDK checkout and Node 24.22.3. All 108
planned image references matched the previous inventory, including the
SDK watchdog once per architecture. The platform tests check component
identity, mode and native builder independently of the count.

The [JVM permission fix](https://github.com/Nanofaas/nanofaas-control-plane-java/issues/402)
was tested on Linux AMD64 with both Dockerfiles and the original staged
inputs. All nine nonroot images started under each of the two build masks
(`077` and `022`) and passed 27 HTTP checks per mask. Two additional builds
verified that the control plane loaded optional configuration. These tests
reused previously compiled JARs.

Platform commit `2dd4057556456a5395b064230a90f2abd6dca210` repeated
the six selection checks with the JVM fixes and matched all 108 references.
Its AMD64 native assembly stopped in a test that assumed JVM metadata.
[Java #404](https://github.com/Nanofaas/nanofaas-control-plane-java/pull/404) checks the build
type requested by Gradle. The candidate above includes that change.

At platform commit `6dba8f0266cc363005b48443cbe7ebfad8a292cd`,
BOM SHA-256 `fe462156ba4da936916902dbf3c0ca96e7121fe80f41c22dac1a2ba31037d902`,
a clean checkout validated all six release selections and the six core,
forecasting and demo recipes. The release selections matched the original
108 unique references, SDKs, modes and builders. The release inputs were
the files above with plugin 0.1.11, registry `127.0.0.1:5000/nanofaas`
and [the documented architecture and tag arguments](../README.md#java-release-profiles).
The platform suite passed 107 tests and 14 subtests. With the new
[worker verifier](../scripts/check_release.py) at `0d9ade8`, it passed
123 tests and 14 subtests. All four `PlatformBomTest` cases passed on the
same tree as the [0.1.11 plugin release](https://github.com/Nanofaas/nanofaas-gradle-plugin/actions/runs/50251789601).

### Assembly evidence for the candidate

| Profile | Linux AMD64 | Linux ARM64 |
| --- | --- | --- |
| default | Pending (33 images) | Pending (33 images) |
| jvm | Verified (9 images) | Pending (9 images) |
| native | Verified (12 images) | Earlier catalog only (11 images) |

Both AMD64 jobs used a clean checkout of `6dba8f0` with the BOM above,
[Java main after #404](https://github.com/Nanofaas/nanofaas-control-plane-java/actions/runs/50295545170),
the registry above and temporary Git mappings before the repository renames.

**JVM.** The worker ran `validateRecipe` and `assembleRecipe` with tag
`v0.24.0-amd64-jvm`, Docker BuildKit and umask `077`. The previous nine
images were retained under separate local tags. All nine new IDs differed.

- [JVM recipe](../recipes/release/jvm.yaml) SHA-256
  `4c6b360b0b3915270f2fa6ecb31f2881a80b034c80149fac94397d74ea5c446e`.
- Worker report `build/recipes-by-architecture/amd64/release-jvm/distribution.json`
  SHA-256 `57034f7922ea3f0b8ff05277c4637877fb38c9e9a569a1bbb3f7d0b6dc7054a7`.
  The native report retained its original checksum.
- The worker verified pins, inventory, image IDs and target platform.
  All 27 files extracted from the images matched the staged hashes and
  had owner and group `0:65532` with mode `0640`, covering the regression
  in [#402](https://github.com/Nanofaas/nanofaas-control-plane-java/issues/402).
- The first HTTP probe misread JVM cgroup warnings as status codes.
  A probe with an explicit response marker passed 27 checks on the same
  nine nonroot image IDs, including three control-plane checks.

**Native.** The worker used the container builder and tag `v0.24.0-amd64-native`.
GraalVM targeted `x86-64-v3` at optimization level 3, with G1 for Java and
Serial GC for Java Lite. These results cover that CPU target.

- [Native recipe](../recipes/release/native.yaml) SHA-256
  `905739788337c2bdb674a6ae2db478b4d762d35e4ec40017d90f8f7d86f40753`.
- Worker report `build/recipes-by-architecture/amd64/release-native/distribution.json`
  SHA-256 `0916fc8e47a999460d03361c72043222fdf9a89389fd95b25d06eeaa27a1eba9`.
  The original report records each local image ID and all 60 file hashes.
- The worker verified the inventory, source pins, file hashes, image IDs,
  OS and architecture. All 12 executables extracted from the images matched
  the staged binaries. The 11 function and service images retained their IDs
  from the PR build. The control plane had a new ID at the merge revision.
- HTTP checks passed on all 12 nonroot images. Three covered control-plane
  liveness, readiness and the empty function list. The other 35 exercised
  functions and services on loopback. Registry publication and verification
  through the final repository URLs remain pending.

Offline NanoLab checks at `8b0bdecd` parsed both AMD64 reports. The release
validator rejected copies with the wrong architecture, tag, source revision
or file contents for each profile. The live consumer check used the ARM64
sample below.

### ARM64 migration sample

A clean checkout of `cc2bcae0466521f3f929e75c2080e1426bd84152` used the
same BOM, registry and temporary Java mapping as the AMD64 builds. Gradle
ran on macOS with JDK 25 and Node 24.22.3. Docker Desktop built and ran
the images on Linux ARM64. The [sample](../tests/fixtures/migration-sample.yaml)
uses tag `migration-arm64-cc2bcae`. It covers six of the 33 images in the
ARM64 default selection. The official default build remains pending.

- Recipe SHA-256 `4d0daea6f4130eb47b4661df465f1a17dcaa771d99004c1546409999afb9bd2c`.
- Report `build/recipes-by-architecture/arm64/migration-sample/distribution.json`
  SHA-256 `84c7870b094559e8df68fdeea3da7f963d1866c22d49fbe3a7b0eb8bf7ea7977`.
- `validateRecipe` and `assembleRecipe` passed. The worker checked the source
  revisions, three JVM server files and six local Linux ARM64 image IDs.
  The server has no image in this profile.
- All 16 HTTP checks passed using those IDs. Bash, Go, JavaScript, Python
  and Rust each passed the three catalog cases for `word-stats`. The SDK
  watchdog ran a test handler in warm STDIO mode.
- NanoLab `8b0bdecd` verified the staged files offline and returned the same
  six IDs. It rejected altered architecture, tag, source revision and JAR
  contents.

### NanoLab distribution consumption

The local NanoLab branch at `78a4710d13dd75ce4d2892685d8bae115f7049d5`
consumed the ARM64 sample above on 2026-12-18. The trusted input directory
held only `platform-revision`, `bom.yaml` and the original sample YAML,
exported from the clean platform commit. The build output stayed separate.

```sh
set -- --profile-root "$inputs" --profile tests/fixtures/migration-sample.yaml \
  --architecture arm64 --tag migration-arm64-cc2bcae --distribution "$report"
nanolab release plan "$@"
nanolab release run "$@"
```

The plan succeeded with an empty `PATH`. The single worker run had only
Docker on `PATH`. It verified the three staged files and inspected all six
Linux ARM64 image tags. The IDs matched the earlier HTTP probes and the
report digest was unchanged. No build, container launch or push occurred.
This covers consumption of a local distribution. The
[CLI comparison](#local-cli-comparison) has separate historical inputs.

### Migration acceptance

For migration, require all six selections, the two verified AMD64 assemblies,
the [ARM64 sample](../README.md#arm64-migration-sample) and a real NanoLab
release consumer. Use test reports for offline coverage of all six combinations.
Keep the [verified recovery tag](#manual-recovery). Reuse a distribution when the selected
sources, recipe, parameters, target and required provenance match. Preserve
its original `distribution.json` and check its file hashes and local image
IDs on the worker. Rebuild only affected or missing outputs. Selection
checks alone cannot authorize retirement or promotion.

## One-shot queue comparison on 2026-12-20

The minimal Docker profile selects build-metadata, container-deployment-provider,
forecasting, offload and p2p-discovery. CI adds sync-queue for the second
case. Both implementations used the Rust diagnostic workload from functions
`2585c385` with the same input.

- Java `5d5488d06` passed the [JVM](https://github.com/Nanofaas/nanofaas-control-plane-java/actions/runs/50600108684/job/156133392853)
  and [native](https://github.com/Nanofaas/nanofaas-control-plane-java/actions/runs/50600108684/job/156133392875)
  cluster checks for both selections.
- Rust `f6fcfdb` passed the [Linux Docker checks](https://github.com/Nanofaas/nanofaas-control-plane-rust/actions/runs/50598778877/job/156128784133).
  Manual, scheduled and two-node forwarding probes returned
  `3141142004419441389` for both selections.

The Rust recipe now defaults to the same minimal selection as Java.
These workload checks do not qualify images for publication.

## Local validation

The [SDK](https://github.com/Nanofaas/nanofaas-sdks) and
[function catalog](https://github.com/Nanofaas/nanofaas-functions) are
available at their BOM URLs. For the dispatcher and Rust SDK probe, set
`SDK_REPO` to a clean SDK clone at the pinned revision. The
[source reference audit](#source-reference-audit) uses the same SDK pin.
SDK main provides the historical comparison only.

Fetch the [Java](https://github.com/Nanofaas/nanofaas-control-plane-java)
and [Rust](https://github.com/Nanofaas/nanofaas-control-plane-rust) sources
directly. The BOM pins include [Java #393](https://github.com/Nanofaas/nanofaas-control-plane-java/pull/393)
and [Rust #26](https://github.com/Nanofaas/nanofaas-control-plane-rust/pull/26).
Run `python3 scripts/check_migration.py sources` with GitHub CLI access
to verify repository IDs, names and commits. Do not configure `insteadOf`
rules for the previous repository names.

For checks that take local paths, set `JAVA_REPO` and `RUST_REPO` to the
absolute paths of clean clones at the BOM revisions.

## Core contract for issue [#392](https://github.com/Nanofaas/nanofaas-control-plane-java/issues/392)

The control plane exposes the replica operations only in a managed provider
build. The CLI derives this capability from the composed OpenAPI document.
The Java managed source set and the shared deployment-provider fragment
are selected together. The offload module owns its additional response
headers and failure schema.

Both control planes validate explicit HTTP timeout values on registration
and update. The maximum is 300000 ms, inclusive. The check applies at
the HTTP boundary to keep previous catalogs readable. A rejected update
must leave the stored value unchanged.

The matrix checks these requirements independently for each server before
comparing their reports. It still compares the entire normalized core
document and requires every previously selected profile.

## Forecasting and P2P contract for issue [#389](https://github.com/Nanofaas/nanofaas-control-plane-java/issues/389)

The core pair excludes both modules. The forecasting-p2p pair includes
them and starts each server twice with fresh local state. With the switches
off, the routes remain documented. Forecast GET and PUT return 404. The
disabled P2P admin gate returns an empty 404. A build without the module
uses the ordinary unknown-route response.

With the switches on, upload a trace with a revision and generation above
the signed 32-bit range and read back its summary. The wire format uses
signed 64-bit integers for both identifiers, an integer schema version
and a string rate unit. Verify that a mixed PATCH with an unknown key
returns 400 and preserves the entire P2P configuration before applying a
valid change. The OpenAPI document must remain structurally identical
across the two launches and between implementations.

## Catalog alignment for issues [#390](https://github.com/Nanofaas/nanofaas-control-plane-java/issues/390) and [#391](https://github.com/Nanofaas/nanofaas-control-plane-java/issues/391)

The functions commit includes the word-stats contract fixes and pins the
SDK commit with versioned Rust vendor directories. Keep the SDK gitlink,
all 42 function deployments, warm-echo and the native Python and Rust
dependencies at the same revision. Update the functions and SDK entries
in the BOM together after committing the catalog changes.

A clean local checkout passed the catalog checks and prepared all 43
consumers. The six uv locks and five Cargo locks passed native checks.
The Go SDK content and version are unchanged. The original Go tag test used a disposable mirror. On 2026-12-18 both
public SDK tags and the functions gitlink resolved to `392fd92`.
The [Go handler cleanup race](https://github.com/Nanofaas/nanofaas-sdks/issues/3)
reproduced in both SDK copies. The failed jobs on the [Java post-merge
run](https://github.com/Nanofaas/nanofaas-control-plane-java/actions/runs/50289389736) passed
on retry. The [next Java run](https://github.com/Nanofaas/nanofaas-control-plane-java/actions/runs/50295545170)
passed on the BOM revision. The race remains open.

## Candidate verification on 2026-12-18

Platform `244f7ab526cadc99317f77ba42d8e56a99871f24` used functions
`13598af5a0b5f13286dc3fa05ece83df68251a3a`, the [Java, Rust and SDK revisions](#inputs-before-sdk-0241)
listed above, plugin 0.1.11 and the temporary
[Git URL mappings](#local-validation). The SHA-256 of `bom.yaml` was
`fe462156ba4da936916902dbf3c0ca96e7121fe80f41c22dac1a2ba31037d902`.

### Contract checks

The host suite passed 134 tests and 14 subtests with both Rust Helm
artifacts required. The Java dispatcher passed with the separate SDK.
Rust dispatched to the pinned Python SDK in four callback configurations.
All 12 combinations of configuration and function status (200, 404, 500)
preserved the result on keyed replay without another dispatch.

On an isolated Linux ARM64 VM, Gradle assembled the four server and CLI
recipes from the BOM. `scripts/run_profiles.py --previous-bom` used
`bom.yaml` from `2dd4057556456a5395b064230a90f2abd6dca210`.
Both `core` and `forecasting-p2p` passed the module, normalized OpenAPI,
HTTP and CLI comparisons. Each server returned the marked 202 response
with `text/plain` and `hello`. Each CLI listed the same function.
The offline tests detected the seven [#389 differences](https://github.com/Nanofaas/nanofaas-control-plane-java/issues/389)
and rejected missing, substituted, unexecuted and divergent profiles.

### Reference deployments

- All four assembly checks passed across the core and demo
  recipes, including the six Docker image IDs. Both Compose smoke
  tests passed. The mixed Rust distribution passed the default and custom
  ingress limits, restart and read-only catalog checks on a dedicated daemon.
- The managed Docker lifecycle passed with Compose settings and with
  minimal settings for each runtime. Each of the four runs invoked
  Java Lite `word-stats` five times, scaled through 1 → 2 → 1 → 0 → 1,
  restarted the server and verified that deleting the function removed
  its workers.
- Two temporary server recipes selected `k8s-deployment-provider` and
  `sync-queue`. Helm 3.18.4 linted and rendered both configurations.
  On single-node k3s v1.37.3+k3s1, each runtime passed five invocations
  using the same Java Lite worker image. Ready EndpointSlices followed
  the replica count. Changing ports with Helm replaced each control-plane
  pod, retained its volume and preserved the function. Deletion returned
  204 and subsequent lookups returned 404. The probe checked resource
  cleanup before removing the namespaces and VM.

These checks cover the pinned local candidate. Production restore, HPA,
multi-node operation and release qualification remain separate checks.

## Initial Linux results on 2026-12-16

The original demo pair used Java `69b42e4cd7da3886af261f5e420a807d3792c2d3`
and Rust `ed294201f39ca452b07f9372ff59ae21b1843f4e`.

A disposable Git fixture at `db9f8d0112fc48f88047775d77ed45dd0d700449`
used that initial BOM and local mirrors.
This SHA identifies the test fixture only. All four Linux ARM64 builds
completed. The two clean core builds each fetched only their selected
server repository. The demo builds selected the same two modules and
the same two function implementations. All four cases in
`uv run --no-project --with pytest --with pyyaml pytest -q tests/assembly.py`
passed, including verification of all six local Docker image IDs.

The initial matrix failed on 37 OpenAPI positions, a replica error mismatch
and a PATCH above the documented maximum. The core profile was retained.
The seven #389 differences also have an offline regression fixture.

The two real servers returned the marked 202 response with output `hello`
and both CLI lists included the same registered function. The Java dispatcher
test ran with the separate SDK checkout. The platform suite passed 71 tests
including Helm configuration probes with native Rust core and two-queue
artifacts. Both Helm deployments rendered the expected server images.
Both isolated Compose runs invoked the Java Lite word-stats image as
EXTERNAL and counted three words, two distinct. The Rust demo needs a
runtime adapter even for this case. Its default CLI was absent from the
image, so the isolated check supplied an Engine version and empty inventory
fixture. The deployment copies in Java remain in place.

## Historical inputs

The first deployment checks, CLI comparison and retirement rehearsal
used plugin **0.1.9**. See the [current retirement audit](java-retirement.md)
for the later checks. Platform commits `d8fe6d8`, `7e6a405`, `56a7149`
and `a08f3dd` all contain the same BOM (Git blob
`997c46e33fa884cc3643cf4e9625f873f1a999ab`). Recover the exact inputs with
`git show 56a7149:bom.yaml`.

| Component | Tested revision |
| --- | --- |
| Java | `b0ef5acc64974e73e25fc15a58c2af1fca9b3942` |
| Rust | `5241dc28c1804a08b1b851501fe425404cd85e09` |
| Functions | `8715d53a23b027792e575533c5591a182d5b998f` |
| SDKs | `392fd9213c0556d3888fd80d18b9914336bc5f67` |

See [the candidate checks](#candidate-verification-on-2026-12-18)
for the current deployments and [NanoLab consumption](#nanolab-distribution-consumption)
for the scope of the CLI evidence.

## Follow-up deployment checks

The [historical inputs](#historical-inputs) passed the Linux ARM64 core and
forecasting-p2p comparisons on platform `d8fe6d8` with temporary Git URL
mappings. Both demos passed assembly checks. The Java and Rust servers
also passed the managed Docker lifecycle on a dedicated daemon using the
Compose settings from `7e6a405`. The four cycles covered scaling through
zero, control-plane restart, 20 invocations and worker deletion.

On an isolated single-node k3s cluster, server-only builds from `7e6a405`
with k8s-deployment-provider and sync-queue passed ten invocations across
the two implementations. The probes checked ready endpoints, worker and
volume continuity during Helm upgrades, and deletion. HPA, multi-node
operation and production restoration remain unverified.

## Local CLI comparison

On 2026-12-17, platform `56a7149759090e9191221e5f433af2a190c7c8ae`
and NanoLab `46475cd40e90e2a49602461b1b5498968099f915` ran
`cli-contract-container.yaml` on macOS ARM64 with Docker Desktop.
Both recipes selected runtime-config and container-deployment-provider.
The control planes and catalogs used the [historical inputs](#historical-inputs).
The local image ID cannot serve as a registry digest for rollback.

| Artifact | SHA-256 |
| --- | --- |
| Java control plane JAR | `79120c2b3705568c0048b74ce7e91b92e1d6649c8300c2a993266f0f5468a11f` |
| Rust control plane | `3b4cde5aa0d15bbffa7144447d922db95da0be21645a0ff359ba38c9561da02e` |
| Reference CLI ZIP | `d0bff83208bc5517fb6c7be7aed98474249e6ab5459abee869975f8dcc1811e0` |
| Rust CLI | `63a2b395d1438554898d22cac5f1bec6c4009e6fe6f953465bc3c67674b746ed` |
| Java word-stats image ID | `7f81392e672121d2c9f435a5e356fae7a7010a06ce8d5a04629737868ad607d4` |

Both servers passed all 19 tasks with the same Java CLI and function image.
The Rust server passed the same 19 tasks with its native CLI. Each run
released its ports and staging directory and left the Docker container
inventory unchanged.

[NanoLab #124](https://github.com/Nanofaas/nanolab/pull/124) closed #118
and #121. Its final staging fix preserved all three plans. The three
local runs above preceded that fix. The release preparation and rollback
tests covered both Gradle version layouts using temporary fixtures.
[NanoLab #125](https://github.com/Nanofaas/nanolab/pull/125) moved all 51
profile validations to the smoke runner. Its [CI](https://github.com/Nanofaas/nanolab/actions/runs/50012524631)
passed the 24-step Java source workflow and validated the profiles offline.
These CI runs still use the Java source pin `9cb4b94ce`.

## Preflight on 2026-12-16

Rust resolves the Java repository by GitHub ID for both the pinned and
scheduled checks. Both lookups worked against GitHub. The
[Rust PR workflow](https://github.com/Nanofaas/nanofaas-control-plane-rust/actions/runs/49861454164)
passed the pinned CLI comparison. The
[Java PR workflow](https://github.com/Nanofaas/nanofaas-control-plane-java/actions/runs/49866167102)
passed the packaged CLI checks and the full release checks. The merge
trees match the tested revisions. Recheck the repository IDs after each
rename before relying on the new URLs.

The pinned SDK and function archives have the same license as Java, Rust
and the platform. All 42 implementation paths in the Java checkout are in
the original function inventory. The catalog and inventory suites passed.
The dispatcher test source matches Java. The relocated Python examples
preserve the original assertions. Their suites passed 36 tests with the
pinned SDK. Recheck these comparisons at the final revisions before deleting
any source copy.

### Check the migration inputs

Run with Python 3.12+ and PyYAML. Each command checks one prerequisite.
The core check uses a clean platform clone containing the builds and live
observations from `run_profiles.py`. It reads that clone's HEAD and requires
the same BOM as this checkout. It rechecks both recipe hashes, artifact
checksums, component revisions, module selection, HTTP, CLI and OpenAPI.
The macOS ARM64 pair from `c079a1ada2a4bf8e036922f9a216bc9872a74013` passed.
A local result does not establish that the components can be fetched.

```sh
python3 -m unittest discover -s tests -p test_migration.py
python3 scripts/check_migration.py core "$PLATFORM_BUILD_CLONE"
python3 scripts/check_migration.py sources
```

### Source reference audit

Set `JAVA_REPO`, `RUST_REPO`, `PLUGIN_REPO` and `SDK_REPO` to clean checkouts
at the [candidate revisions](#candidate-inputs). The 2026-12-18 scan used
local NanoLab `78a4710d13dd75ce4d2892685d8bae115f7049d5` for `NANOLAB_REPO`.
Keep the SDK revision in the BOM for builds and release checks. The scan reports
literal references in the supplied files and exits with status 1 when
any match. Review generated URLs and historical links separately.

```sh
python3 scripts/check_migration.py scan \
  "$RUST_REPO/.github/workflows/cli-api.yml" \
  "$RUST_REPO"/tools/java-oracles/*/run.sh \
  "$JAVA_REPO/runtimes/watchdog/Dockerfile" \
  "$JAVA_REPO"/functions/python/*/Dockerfile \
  "$JAVA_REPO/tools/fn-init/src/fn_init/templates/python/Dockerfile.tmpl" \
  "$SDK_REPO/runtimes/watchdog/Dockerfile" \
  "$NANOLAB_REPO/.github/actions/setup-workspace/action.yml" \
  "$NANOLAB_REPO/packages/nanolab/src/nanolab/assets/one-shot/contracts/provenance.json" \
  "$NANOLAB_REPO/packages/nanolab/src/nanolab/calibration/runner.py" \
  "$NANOLAB_REPO"/packages/nanolab/src/nanolab/assets/calibration/probe*.go \
  "$PLUGIN_REPO/src/main/java/it/unimib/datai/nanofaas/gradle/RecipeRust.java"
```

Use the SDK revision in the BOM and check out the matching plugin tag
`v0.1.13` for this scan. SDK 0.24.1 removed the last old Java coordinate
from these inputs. [Plugin #19](https://github.com/Nanofaas/nanofaas-gradle-plugin/pull/19)
removed the remaining implicit Rust path. Platform builds resolve Rust
from the BOM unless a local override is supplied.

The 2026-12-18 scan reported 11 matching lines in 10 files and exited
with status 1. The earlier count of 10 lines used SDK main after the
watchdog fix. The 0.24.0 release tag still carries the old image source.
That scan included Java's `.github/workflows/mixed-distribution.yml`.
[Java #415](https://github.com/Nanofaas/nanofaas-control-plane-java/pull/415)
removed the workflow after the
[platform replacement](java-retirement.md#mixed-distribution) passed
in both plugin configurations. The command above omits the retired file.
It found no legacy repository coordinates with either the Java BOM pin
or Java `c601b2a65`, and NanoLab `cc2c1e59`.
This is a targeted scan. See [the retirement audit](java-retirement.md)
for active build and deployment consumers.

| Input | Lines | Action at the time of the 2026-12-18 scan |
| --- | ---: | --- |
| Java mixed-distribution workflow | 2 | Change the Rust checkout and its input description together when the new host is reachable. |
| Tagged SDK watchdog Dockerfile | 1 | Use the corrected image source from SDK #1 at the next SDK release. Verify the new tag, gitlink, manifests and locks together. |
| Java watchdog Dockerfile | 1 | Keep the Java copy tied to its build source until retirement. |
| Java Python Dockerfiles and generator | 4 | Retire the three old function copies and generator template after checking their catalog replacements. |
| NanoLab checkout action | 1 | Keep the current public Java name until the rename. Verify the same Java pin against repository ID 1141798325 before switching the URL. |
| NanoLab one-shot provenance | 1 | Recheck the historical Java commit and its five files on the renamed host before updating the URL. |
| Gradle plugin legacy Rust path | 1 | For legacy consumers pass `-PnanofaasRustDir` explicitly when the sibling directory changes. Preserve the published 0.1.11 artifact. |

[NanoLab #126](https://github.com/Nanofaas/nanolab/pull/126) packages the
local calibration probe with the published Go module at `v0.24.0`.
The Linux binary built from the wheel carried the expected SDK checksum.
The public Java checkout resolved the same commit and tree without a personal
token. [SDK #1](https://github.com/Nanofaas/nanofaas-sdks/pull/1) corrected
the watchdog image source on main. The published SDK tags have not moved.

All five one-shot files and their SHA-256 values matched Java commit
`b1aa7f65c7ed0a70c2b94f37092fe62b7e877934`. Preserve historical issue and
PR destinations, including NanoLab links to Java #258, #259 and #262 and
Rust records for Java #288, #289 and #291. Keep previous GHCR coordinates as historical references.

### Repository identity checks

The seven current GitHub names and numeric IDs matched the runbook on
2026-12-18. The four BOM revisions, plugin tag commit and public NanoLab recovery commit resolved.
The platform repository was empty at the time of this check.
The `sources` check requires GitHub CLI
and the final control-plane names. Preserve the Java and Rust IDs in
[repository-ids.json](repository-ids.json) across renames. The SDK and
functions IDs were recorded from the GitHub API at repository creation.
A missing ID blocks the check. It requires the canonical name, numeric ID
and exact commit at each of the four BOM locations. The temporary mappings
cannot satisfy that check. The first public platform candidate and its components used the
[Gradle Plugin Portal release 0.1.11](https://plugins.gradle.org/plugin/io.github.nanofaas.build/0.1.11).
Its source revision was `5ab91510f7704b4dbc7730099f6b29a71f7e35e9`.
The [release workflow](https://github.com/Nanofaas/nanofaas-gradle-plugin/actions/runs/50251789601)
published the plugin. A fresh Gradle cache and empty local Maven repository
resolved its implementation JAR with SHA-256
`5f6915ddada874b457231e5592bfd2ea06bd66c82cde4707967a75f11625fd35`.

### Retirement checks on 2026-12-18

The [Java retirement audit](java-retirement.md) covers the clean and sparse
builds, current CI consumers and remaining deployment dependencies. The
plugin marker and implementation on the Portal matched 0.1.11 and the JAR
hash above. Both SDK tags still resolve to the SDK gitlink. The recovery
tag still identifies the Java BOM input. No BOM pins changed.

The local platform suite passed 153 tests and 23 subtests with the two
Rust Helm probes from the [candidate verification](#candidate-verification-on-2026-12-18).
This includes 18 additional Helm and logging tests. The seven migration
unit tests use fixtures. They do not prove availability of the future URLs.
Gradle ran the dispatcher and invocation classpath tests against the
candidate Java and SDK checkouts. A third test compares the Kubernetes
provider's translated metric names with the external adapter rules in
this platform's Helm chart. The [subsequent CI run](#canonical-source-verification-on-2026-12-19) used the final component URLs.

### Host-specific checks

The platform dispatcher passes the SDK path and full revision to Java
through `nanofaasProtocolSdkDir` and `nanofaasProtocolSdkRevision`.
Java rejects missing, mismatched and dirty inputs before including the SDK
build. `:protocol` consumes `io.github.nanofaas:invocation-api` and the app
consumes `io.github.nanofaas:logging-runtime`. Use a checkout without a
sibling `nanofaas-gradle-plugin` directory to test the published plugin.
An explicit `--plugin` passes `nanofaasPluginDir` to Java. Standalone
Java caches the pinned SDK at `$GRADLE_USER_HOME/nanofaas/protocol/<commit>/sdk`
by default. The functions catalog uses the `.nanofaas/sdk` gitlink. For repeated
platform builds, pass both properties through the Gradle environment as
shown in the [build instructions](../README.md). This keeps the cached
Java sources clean across recipes.

The platform CI reuses the Rust core from the Helm checks. It verifies
the source commit, module selection and binary checksum before the warm
probe. Run from the platform root with the pinned Rust and SDK checkouts.

```sh
uv run --no-project --with pyyaml python scripts/run_rust_sdk.py "$RUST_REPO" "$SDK_REPO" "$RUST_CORE_DIR"
```

All four warm configurations passed with zero callback posts, including
keyed replays without redispatch. The legacy `--callbacks` check failed as
expected with this SDK. Warm handlers complete over HTTP. Keep the one-shot
watchdog callback checks separate.

The 15 Rust reference scripts that assumed a sibling Java checkout now
require `JAVA_REPO`. Use a clone containing baseline
`8a681ff4a83badd28f8350f68f227737e8cb5ce8`. All 15 reject an unset path.
The epoch-timing, flow-units, late-ping and auction probes reproduced seven
reference outputs using the explicit checkout.

### Previous Java image

The original Java tag `v0.24.0` resolves to
`2b8ba6b7a8f3212be7ea092fa55aa2da13ffab9d`. Its chart selects
`ghcr.io/miciav/nanofaas/control-plane:v0.24.0`. The digest below was
observed at rehearsal time. Verify it against release records before any operational use.

```sh
digest=sha256:0e1d4e1bbed608dbcc0cb7ad95d346272216c0fcc260b4cf05c7281d33eebbae
image="ghcr.io/miciav/nanofaas/control-plane@$digest"
docker buildx imagetools inspect --raw "$image" > index.json
python3 scripts/check_migration.py rollback "$digest" index.json
docker pull --platform linux/arm64 "$image"
```

The raw index hash matched. A historical synthetic catalog restore
rehearsal passed on both Linux image variants. The original image lacked
a source revision label. The rehearsal used host builds from `174b85f`
and checked them against the BOM at `52e53e8`. It does not certify the
current candidate.

## Manual recovery

The Java recovery point is `f244bcd3c10b962ec2f44bd7d80959985a26aad7`.
It still includes SDKs, functions, scaffolding and deployment tools.
On 2026-12-18, `git ls-remote`, a fresh fetch and an independent clone of
tag `pre-multirepo-2026-12-18` resolved to this exact commit.
Compose configuration, Helm lint and template rendering passed in that clone.
The tag name falls outside the Java release pattern `v*`.

Use public NanoLab commit `4ede8708cfc05500a34c19efd0f4fee5b865cf9f`.
All six v2 recipe files match the local inventory baseline `e1d5584b`.
The inventory baseline was local. Use the public commit for a fresh checkout.

Run these commands from a new directory without Git URL overrides.
Verify the numeric ID before cloning the historical Java tag.

```sh
set -eu
java_name=Nanofaas/nanofaas-control-plane-java
java_sha=f244bcd3c10b962ec2f44bd7d80959985a26aad7
java_tag=pre-multirepo-2026-12-18
lab_sha=4ede8708cfc05500a34c19efd0f4fee5b865cf9f
test "$(gh api "repos/$java_name" --jq .id)" = 1141798325
test "$(gh api "repos/$java_name" --jq .full_name)" = "$java_name"
test "$(gh api repos/Nanofaas/nanolab --jq .id)" = 1311693206
git clone --branch "$java_tag" --single-branch "https://github.com/$java_name.git" java
test "$(git -C java rev-parse HEAD)" = "$java_sha"
git clone https://github.com/Nanofaas/nanolab.git lab
git -C lab checkout --detach "$lab_sha"
test "$(git -C lab rev-parse HEAD)" = "$lab_sha"
export NANOFAAS_ROOT="$PWD/java"
presets="$PWD/lab/packages/nanolab/src/nanolab/assets/presets/recipes"
for arch in amd64 arm64; do
  for profile in default jvm native; do
    test -f "$presets/release-$arch-$profile.yaml"
  done
done
```

For the previous local container setup, use the Compose definition in
the recovered Java checkout. On a dedicated Docker host the control plane
mounts the Docker socket and uses the named `nanofaas` network. Select
the original container provider and build the local image from the tagged
source. Use the archived NanoLab revision to reproduce the historical v2 flow.

```sh
cd "$NANOFAAS_ROOT"
export NANOFAAS_BUILD_REVISION="$(git rev-parse HEAD)"
export NANOFAAS_BUILD_DIRTY=false
export NANOFAAS_CONTROL_PLANE_MODULES=container-deployment-provider
export NANOFAAS_CONTROL_PLANE_IMAGE="nanofaas-recovery/control-plane:$java_tag"
docker compose -f deploy/compose/compose.yaml config --quiet
docker compose -f deploy/compose/compose.yaml up -d --build
curl --fail --retry 20 --retry-connrefused --retry-delay 2 http://localhost:8081/actuator/health/readiness
```

No production installation needs restoring for this migration. The verified
source tag and manual instructions are the recovery requirement. Historical
image checks remain evidence only. Published images still require OCI digests.

## Pending release checks

Repository separation and image promotion have separate acceptance criteria.

- Repeat affected checks on source or deployment changes. Reuse
  [NanoLab evidence](#nanolab-distribution-consumption) only for matching
  revisions and the same consumption path.
- Before image publication, run [release qualification](../.github/workflows/release-qualification.yml)
  for all six official assemblies and the combined inventory on the release
  revision. The packaged function contracts and migration sample cover
  different selections.
- Verify registry digests and catalog fixes against published inputs.
  [Plugin #9](https://github.com/Nanofaas/nanofaas-gradle-plugin/issues/9)
  tracks coordinated publication separately from these checks.
