# Migration status

Follow the [cutover runbook](cutover.md) for promotion order, checkout
migration, the Java and Rust dependency trials and rollback evidence.

The platform candidate is still local. The temporary GitHub repository
[`nanofaas-platform`](https://github.com/Nanofaas/nanofaas-platform)
has ID 1499351215. Its release checks require both control planes to be
reachable at the final URLs. The current Java repository still owns the original
recipes, SDKs and deployment assets.
Do not reuse its URL or retire those copies until the final cutover checks
have passed. Revert to the existing Java checkout for the previous workflow.

## Candidate inputs

| Role | Repository after migration | Revision | Version |
| --- | --- | --- | --- |
| Java | nanofaas-control-plane-java | f244bcd3c10b962ec2f44bd7d80959985a26aad7 | 0.24.0 |
| Rust | nanofaas-control-plane-rust | 4c37e34403c06754019f13629ca1c7bc5d29bf14 | 0.1.0 |
| SDKs | nanofaas-sdks | 392fd9213c0556d3888fd80d18b9914336bc5f67 | 0.24.0 |
| Functions | nanofaas-functions | 13598af5a0b5f13286dc3fa05ece83df68251a3a | 0.1.0 |
| Gradle plugin | nanofaas-gradle-plugin | 5ab91510f7704b4dbc7730099f6b29a71f7e35e9 | 0.1.11 |

The plugin upgrade landed in [Java #399](https://github.com/Nanofaas/nanofaas/pull/399),
[Rust #28](https://github.com/Nanofaas/nanofaas-rust/pull/28) and
[functions #6](https://github.com/Nanofaas/nanofaas-functions/pull/6).
Each merge tree matched its tested PR head. [Java #398](https://github.com/Nanofaas/nanofaas/pull/398)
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

The wrapper, license and seven legacy Java recipes come from the Java
repository. The v2 Rust demo comes from `recipes/gradle/local-demo-rust.yaml`
in the Rust repository. The core recipes are new. The BOM declares core and forecasting-p2p pairs. A listed profile is a verification
requirement, not a claim that the pair has passed.

The [SDK CI run](https://github.com/Nanofaas/nanofaas-sdks/actions/runs/49819731001)
passed before tagging. Both `v0.24.0` and `sdks/go/v0.24.0` resolve to the
SDK commit above. Installing `fn-init` from that public commit generated all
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

The [JVM permission fix](https://github.com/Nanofaas/nanofaas/issues/402)
was tested on Linux AMD64 with both Dockerfiles and the original staged
inputs. All nine nonroot images started under each of the two build masks
(`077` and `022`) and passed 27 HTTP checks per mask. Two additional builds
verified that the control plane loaded optional configuration. These tests
reused previously compiled JARs.

Platform commit `2dd4057556456a5395b064230a90f2abd6dca210` repeated
the six selection checks with the JVM fixes and matched all 108 references.
Its AMD64 native assembly stopped in a test that assumed JVM metadata.
[Java #404](https://github.com/Nanofaas/nanofaas/pull/404) checks the build
type requested by Gradle. The candidate above includes that change.

Before retiring the v2 profiles, run the six assemblies on native workers,
compare the actual image IDs and reports with the plan, and verify the
NanoLab consumer and rollback. Selection checks alone cannot authorize
retirement or promotion.

## Local validation

The [SDK](https://github.com/Nanofaas/nanofaas-sdks) and
[function catalog](https://github.com/Nanofaas/nanofaas-functions) are
available at their BOM URLs. For the dispatcher and Rust SDK probe, set
`SDK_REPO` to a clean SDK clone at the pinned revision. The
[source reference audit](#source-reference-audit) checks newer metadata separately.

The control-plane changes landed on the original repositories through
[Java #393](https://github.com/Nanofaas/nanofaas/pull/393) and
[Rust #26](https://github.com/Nanofaas/nanofaas-rust/pull/26).
While both repositories still have their original names, use a disposable
shell with no other Git overrides. Confirm the repository IDs in the
[runbook](cutover.md#identity-and-ownership) before using these mappings.
Exit this shell before checking canonical sources or running release tasks.
These builds are for local validation only.

```sh
export GIT_CONFIG_COUNT=2
export GIT_CONFIG_KEY_0="url.https://github.com/Nanofaas/nanofaas.git.insteadOf"
export GIT_CONFIG_VALUE_0=https://github.com/Nanofaas/nanofaas-control-plane-java
export GIT_CONFIG_KEY_1="url.https://github.com/Nanofaas/nanofaas-rust.git.insteadOf"
export GIT_CONFIG_VALUE_1=https://github.com/Nanofaas/nanofaas-control-plane-rust
```

For checks that take local paths, set `JAVA_REPO` and `RUST_REPO` to the
absolute paths of clean clones at the BOM revisions.

## Core contract for issue [#392](https://github.com/Nanofaas/nanofaas/issues/392)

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

## Forecasting and P2P contract for issue [#389](https://github.com/Nanofaas/nanofaas/issues/389)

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

## Catalog alignment for issues [#390](https://github.com/Nanofaas/nanofaas/issues/390) and [#391](https://github.com/Nanofaas/nanofaas/issues/391)

The functions commit includes the word-stats contract fixes and pins the
SDK commit with versioned Rust vendor directories. Keep the SDK gitlink,
all 42 function deployments, warm-echo and the native Python and Rust
dependencies at the same revision. Update the functions and SDK entries
in the BOM together after committing the catalog changes.

A clean local checkout passed the catalog checks and prepared all 43
consumers. The six uv locks and five Cargo locks passed native checks.
The Go SDK content and version are unchanged. The Go release tag was
simulated in a disposable mirror as described in the functions README.
Verify the actual tag against the SDK commit before promotion.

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

The deployment checks, CLI comparison and [retirement rehearsal](java-retirement.md)
below used plugin **0.1.9**. Platform commits `d8fe6d8`, `7e6a405`, `56a7149`
and `a08f3dd` all contain the same BOM (Git blob
`997c46e33fa884cc3643cf4e9625f873f1a999ab`). Recover the exact inputs with
`git show 56a7149:bom.yaml`.

| Component | Tested revision |
| --- | --- |
| Java | `b0ef5acc64974e73e25fc15a58c2af1fca9b3942` |
| Rust | `5241dc28c1804a08b1b851501fe425404cd85e09` |
| Functions | `8715d53a23b027792e575533c5591a182d5b998f` |
| SDKs | `392fd9213c0556d3888fd80d18b9914336bc5f67` |

For the [current candidate](#candidate-inputs), Gradle validated the six
platform recipes and six release recipes generated by the local NanoLab
planner using the current GitHub repository names. Repeat the deployment
and CLI comparisons before promoting this BOM.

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
[Rust PR workflow](https://github.com/Nanofaas/nanofaas-rust/actions/runs/49861454164)
passed the pinned CLI comparison. The
[Java PR workflow](https://github.com/Nanofaas/nanofaas/actions/runs/49866167102)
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

Set `JAVA_REPO`, `RUST_REPO` and `PLUGIN_REPO` to clean checkouts at
the candidate revisions. For this scan only, use the merged SDK checkout
`fed855c70d7f7f68e963806f1c1b430b4e0e22ce` for `SDK_REPO` and NanoLab
`4ede8708cfc05500a34c19efd0f4fee5b865cf9f` for `NANOLAB_REPO`.
Keep the SDK revision in the BOM for builds and release checks. The scan reports
literal references in the supplied files and exits with status 1 when
any match. Review generated URLs and historical links separately.

```sh
python3 scripts/check_migration.py scan \
  "$RUST_REPO/.github/workflows/cli-api.yml" \
  "$RUST_REPO"/tools/java-oracles/*/run.sh \
  "$JAVA_REPO/.github/workflows/mixed-distribution.yml" \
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

On 2026-12-17 this selection produced 10 matching lines in 9 files, down
from 15 in 13 at NanoLab #125 and the tagged SDK revision. This list tracks
coordinates that need attention when the repositories change names.
It cannot establish that the [Java copies are safe to remove](java-retirement.md).

| Input | Lines | Required action |
| --- | ---: | --- |
| Java mixed-distribution workflow | 2 | Change the Rust checkout and its input description together when the new host is reachable. |
| Java watchdog Dockerfile | 1 | Keep the Java copy tied to its build source until retirement. |
| Java Python Dockerfiles and generator | 4 | Retire the three old function copies and generator template after checking their catalog replacements. |
| NanoLab checkout action | 1 | Keep the current public Java name until the rename. Verify the same Java pin against repository ID 1141798325 before switching the URL. |
| NanoLab one-shot provenance | 1 | Recheck the historical Java commit and its five files on the renamed host before updating the URL. |
| Gradle plugin legacy Rust path | 1 | For legacy consumers pass `-PnanofaasRustDir` explicitly when the sibling directory changes. Keep the published 0.1.9 artifact immutable. |

[NanoLab #126](https://github.com/Nanofaas/nanolab/pull/126) packages the
local calibration probe with the published Go module at `v0.24.0`.
The Linux binary built from the wheel carried the expected SDK checksum.
The public Java checkout resolved the same commit and tree without a personal
token. [SDK #1](https://github.com/Nanofaas/nanofaas-sdks/pull/1) corrected
the watchdog image source on main. The published SDK tags have not moved.

All five one-shot files and their SHA-256 values matched Java commit
`b1aa7f65c7ed0a70c2b94f37092fe62b7e877934`. Preserve historical issue and
PR destinations, including NanoLab links to Java #258, #259 and #262 and
Rust records for Java #288, #289 and #291. Keep previous GHCR image
coordinates available for rollback.

### Repository identity checks

The seven current GitHub names and numeric IDs matched the runbook on
2026-12-17. All six published component and NanoLab commits resolved.
The platform repository was empty. The `sources` check requires GitHub CLI
and the final control-plane names. Preserve the Java and Rust IDs in
[repository-ids.json](repository-ids.json) across renames. The SDK and
functions IDs were recorded from the GitHub API at repository creation.
A missing ID blocks the check. It requires the canonical name, numeric ID
and exact commit at each of the four BOM locations. The temporary mappings
cannot satisfy that check. The platform and its components use the
[Gradle Plugin Portal release 0.1.11](https://plugins.gradle.org/plugin/io.github.nanofaas.build/0.1.11).
The plugin revision above identifies the source of the published release.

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

The raw index hash matched. Both Linux child digests passed the
[synthetic catalog restore](cutover.md#rollback-rehearsal) with the Java
and Rust candidates. The original image lacked a source revision label.
Keep previous release inputs available until the full deployment and
backup restore have been demonstrated in the target environment.

## Pending release checks

- Repeat the full profile matrix with reachable upstream commits on Linux.
- Verify the #390 and #391 fixes against published SDK and functions inputs
  before closing either issue.
- Recheck consumer builds and deployment after retiring duplicate sources.
  Keep multi-platform publication disabled until plugin issue #9 is resolved.
- Verify reachable component URLs and repository IDs, then record previous
  OCI digests and prove rollback before cutover.
