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
| Java | nanofaas-control-plane-java | b0ef5acc64974e73e25fc15a58c2af1fca9b3942 | 0.24.0 |
| Rust | nanofaas-control-plane-rust | 5241dc28c1804a08b1b851501fe425404cd85e09 | 0.1.0 |
| SDKs | nanofaas-sdks | 392fd9213c0556d3888fd80d18b9914336bc5f67 | 0.24.0 |
| Functions | nanofaas-functions | 8715d53a23b027792e575533c5591a182d5b998f | 0.1.0 |
| Gradle plugin | nanofaas-gradle-plugin | 55b2832bfa753e717e17f51519cd178ac2be201e | 0.1.9 |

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

## Local validation

The [SDK](https://github.com/Nanofaas/nanofaas-sdks) and
[function catalog](https://github.com/Nanofaas/nanofaas-functions) are
available at their BOM URLs. For the dispatcher, Rust SDK probe and
migration scan, set `SDK_REPO` to a clean SDK clone at the pinned revision.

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

The original pair used Java `69b42e4cd7da3886af261f5e420a807d3792c2d3`
and Rust `ed294201f39ca452b07f9372ff59ae21b1843f4e`. The demo and
NanoLab results below refer to that pair.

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
fixture. Managed container startup and recovery still require a dedicated
daemon. The deployment copies in Java remain in place.

## Local CLI comparison

The clean macOS ARM64 fixture `3fbbfd1148de8ea9e46f408141702052d3cb7ac9`
used the original pair above. Both recipes include runtime-config and
container-deployment-provider. The reference is the Java CLI from the Java
distribution. The local image ID is specific to this build, and cannot
serve as a registry digest for rollback.

| Artifact | SHA-256 |
| --- | --- |
| Java control plane JAR | `7df21441ac45b55fc66ec85ecac1a39ad63f7602d8faf770ef9b3d974b875228` |
| Rust control plane | `6ca7ae1446fec543f949f5d293da0644fb6c930f58001f984bf7a545a5942592` |
| Reference CLI ZIP | `d0bff83208bc5517fb6c7be7aed98474249e6ab5459abee869975f8dcc1811e0` |
| Java word-stats image ID | `7f81392e672121d2c9f435a5e356fae7a7010a06ce8d5a04629737868ad607d4` |

Both servers passed all 19 tasks in `cli-contract-container.yaml` on
Docker Desktop with the same CLI and function image, including invocation,
scaling, replacement and teardown. The ordered task IDs matched. The Java
run used the original contract assertion. The first Rust attempt exposed
a leaked `NANOFAAS_ROOT` and the second exposed a YAML-only substring check.
NanoLab now keeps the checkout variable in the parent and checks OpenAPI 3
and the exact functions path in parsed YAML or JSON. The third Rust run
passed. The packaged Java OpenAPI document also passed the new assertion
offline. The Rust CLI passed a separate staging and version probe only.

The isolated NanoLab changes are in `0ce7a3eb` and `9cf4bae5` on
`feat/verified-distribution`, based on `85b21b56`. The targeted suite passed
489 tests with 3 mode-specific skips. The Gradle version reader understands
the Java property, but release rewriting remains unverified. These results
apply to the CLI scenario with two selected modules. Rebuild both reports
before repeating that comparison on the current candidate.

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
python3 scripts/check_migration.py scan \
  "$RUST_REPO/.github/workflows/cli-api.yml" \
  "$RUST_REPO"/tools/java-oracles/*/run.sh \
  "$JAVA_REPO/runtimes/watchdog/Dockerfile" \
  "$SDK_REPO/runtimes/watchdog/Dockerfile" \
  "$NANOLAB_REPO/packages/nanolab/src/nanolab/assets/one-shot/contracts/provenance.json"
python3 scripts/check_migration.py sources
```

The initial scan found 23 references. The 20 references in 15 Rust scripts
have been removed. The remaining three are the two watchdog OCI labels
and the NanoLab provenance record. Use the actual build source for each
label. All five NanoLab files and recorded hashes match Java commit
`b1aa7f65c7ed0a70c2b94f37092fe62b7e877934`. Check the commit again on the
new host before changing provenance. Review generated URLs and historical
links separately, including NanoLab references to Java #258, #259 and #262
and Rust verification records for Java #288, #289 and #291.

The source check requires GitHub CLI. Preserve the Java and Rust IDs in
[repository-ids.json](repository-ids.json) across renames. The SDK and
functions IDs were recorded from the GitHub API at repository creation.
A missing ID blocks the check. It requires the canonical name, numeric ID
and exact commit at each of the four BOM locations. The temporary mappings
cannot satisfy that check. The platform and its components use the
[Gradle Plugin Portal release 0.1.9](https://plugins.gradle.org/plugin/io.github.nanofaas.build/0.1.9).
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
- Check integration, deployment, component CI and migration of NanoLab #118.
  Keep multi-platform publication disabled until plugin issue #9 is resolved.
- Verify reachable component URLs and repository IDs, then record previous
  OCI digests and prove rollback before cutover.
