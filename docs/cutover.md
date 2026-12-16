# Repository cutover runbook

Status on 2026-12-16 — **hold**. Use the existing repositories and deployment.
The [candidate inputs](migration.md#candidate-inputs) are local. The checks
below describe when it is safe to proceed. No repository rename, deletion,
release, tag, image push or live deployment is part of the rehearsal.

## Identity and ownership

| Current source | Destination under Nanofaas | Identity to retain | Migration work |
| --- | --- | --- | --- |
| nanofaas | nanofaas-control-plane-java | 1141798325 | Preserve Java issues, tags and releases. Keep the Java CLI here. |
| nanofaas-rust | nanofaas-control-plane-rust | 1479116423 | Keep the Rust CLI and the ID-based Java CI lookup. |
| Local SDK catalog | nanofaas-sdks | Record at creation | Own SDKs, invocation API, logging runtime, watchdog, runtime contracts and fn-init. |
| Local function catalog | nanofaas-functions | Record at creation | Own functions, services, fixtures, SDK gitlink and native locks. |
| Local platform | Temporary name, then nanofaas | Record both before and after the rename | Own BOM, combined recipes, cross-repository tests, Helm and Compose. |
| nanofaas-gradle-plugin | Unchanged | 1428135107 | Own plugin publication and recipe selection. |
| nanolab | Unchanged | 1311693206 | Consume verified distributions. Reconcile issue [#118](https://github.com/Nanofaas/nanolab/issues/118) separately. |

Do not infer ownership from a GitHub redirect. Before changing any remote,
check the repository ID, full name and commit. Record the new SDK and
functions IDs in [repository-ids.json](repository-ids.json) independently
of the URLs in the BOM. GitHub did not resolve the candidate Java, Rust,
plugin or NanoLab SHAs on the existing repositories during this check.

## Promotion order

1. **Freeze the previous release.** Save the chart, release values, image
   digests, ready endpoints, registered function inventory and a consistent
   catalog backup for each installation. Prove restoration in isolation.
   Preserve deployments and historical commits throughout the transition.
2. **Prepare the plugin.** The [Plugin Portal](https://plugins.gradle.org/plugin/io.github.nanofaas.build)
   listed 0.1.8. The 0.1.9-SNAPSHOT candidate passed 383 tests, Gradle
   validation and a consumer build using an isolated Maven repository.
   Its CI publishes on a matching release tag. Only publish an approved,
   tested non-snapshot version. Verify the marker and implementation on
   the portal from a clean cache before removing any local override.
   Keep multi-platform publishing disabled while [plugin #9](https://github.com/Nanofaas/nanofaas-gradle-plugin/issues/9) is open.
3. **Prove plugin consumption.** Update Java's `nanofaasGradlePluginVersion`
   (currently 0.1.8), the platform's `nanofaasPluginVersion` and
   `bom.yaml` together. Rust and functions still apply the plugin conditionally.
   Both exposed `validateRecipe` with `-PnanofaasPluginDir` and lacked it
   without that checkout. Add a released marker path before dropping the
   CI checkout or the platform's delegation flags. Verify each from a fresh
   checkout with `./gradlew help --task validateRecipe` and the real recipes.
   The SDK role intentionally owns its lifecycle without distribution tasks.
4. **Promote the catalogs in dependency order.** After approval, create
   the SDK, functions and temporary platform repositories. Run SDK CI,
   including scaffolding, before tagging. For version X, `vX` and
   `sdks/go/vX` must resolve to the same SDK commit. Check the gitlink,
   all 43 deploy pins, six Python and five Rust lock pairs, Go sums and
   npm integrity before accepting the functions commit. Run its CI and
   update both catalog pins in the platform together. Do not move existing
   release tags. If a candidate changes, rebuild the consumers.
5. **Migrate consumers under their current identities.** Use a temporary
   integration BOM or mirrors while the final names are unavailable.
   Prove the Java and Rust checks below, update watchdog image provenance,
   and reconcile NanoLab in isolation. Keep existing copies until the new
   consumers build and run. Retire duplicates in separate reviewed PRs
   after inventory, license, CI and release checks. Keep release workflows
   for the previous distribution available.
6. **Rehearse the full matrix.** Rebuild server-only, CLI, functions-only
   and combined distributions from clean clones. Run both BOM profiles,
   both demos and the [assembly and deployment checks](../README.md).
   Include the external catalog, SDK fork and negative selection tests.
   Require a separate approval for every real NanoLab run and retry.
   A new BOM requires new reports. Never relabel a previous build.
7. **Rename hosts last, with the old Java name still vacant.** After
   explicit approval, rename the two hosts and verify each ID against
   its new canonical name. Update consumer remotes, CI, OCI labels,
   release links, badges, scripts and issue references while the old
   name is free. Recheck all commits and old tags using the new URLs.
   Run the [migration checks](migration.md#check-the-migration-inputs)
   and the remote Linux matrix. Stop on any unexpected identity,
   stale coordinate or missing commit.
8. **Assign the old name to the platform only after verification.**
   Verify the temporary platform's ID survives the rename and differs
   from the Java ID. Repeat identity, checkout and release checks.
   The platform must never become the source for historical Java tags.

### Host-specific checks

The local Java experiment used a disposable client and an explicit
`--include-build` of the SDK checkout. The client consumed
`io.github.nanofaas:invocation-api:0.24.0` from common and
`io.github.nanofaas:logging-runtime:0.24.0` from the app. All 34 common
tests passed. The boot JAR contained both exact SDK JARs, with no handler
or Java function SDK. The CLI contained the same invocation JAR and
reported 0.24.0. The pinned Java tree still uses local projects.
Require explicit, revision-verified resolution in standalone and delegated
builds before deleting those projects.

The Rust process test accepts an explicit SDK root. Move orchestration to
the platform and pass the pinned SDK checkout and server binary. Run this
from the Rust root after a locked SDK install.

```sh
uv sync --project "$SDK_REPO/sdks/python" --locked
python3 scripts/check_sdk_python_local.py --server-binary "$RUST_SERVER" \
  --sdk-root "$SDK_REPO/sdks/python" \
  --python "$SDK_REPO/sdks/python/.venv/bin/python" --retries --idempotency
```

All four warm configurations passed with zero callback posts, including
keyed replays without redispatch. The legacy `--callbacks` check failed as
expected with this SDK. Warm handlers complete over HTTP. Keep the one-shot
watchdog callback checks separate.

The Rust Java reference scripts use baseline
`8a681ff4a83badd28f8350f68f227737e8cb5ce8`. A platform checkout at
`../nanofaas` reproduced the failure of the epoch-timing probe. Replace
the sibling assumption with an explicit Java path and verify the baseline
exists there. Trial copies of the epoch-timing, flow-units, late-ping and
auction scripts reproduced seven reference outputs. The original 15
scripts and their reproduction instructions still need migration.

### Consumer instructions after the renames

Run the following checks before changing a historical Java clone. Inspect
the fetch and push remotes separately, including any personal forks. Only
replace an origin that actually tracks the old organization repository.

```sh
set -eu
java_name=Nanofaas/nanofaas-control-plane-java
test "$(gh api "repos/$java_name" --jq .id)" = 1141798325
test "$(gh api "repos/$java_name" --jq .full_name)" = "$java_name"
test "$(gh api "repos/$java_name/commits/v0.24.0" --jq .sha)" = 2b8ba6b7a8f3212be7ea092fa55aa2da13ffab9d
git remote -v
```

For an HTTPS organization clone, the update is
`git remote set-url origin https://github.com/Nanofaas/nanofaas-control-plane-java.git`.
Use the equivalent SSH URL for SSH clones. Verify `git remote -v` again.
Apply the equivalent ID check for Rust before updating its origin.
Preserve existing issue numbers on their owning hosts, including Java
#389–#392. After SDK publication, replace `scripts/fn-init.sh` with
`uv tool install "git+https://github.com/Nanofaas/nanofaas-sdks@${SDK_SHA}"`
using the verified full SDK SHA, then `fn-init greet --sdk python --out ./functions --yes`.
Use the platform checkout for `deploy/helm/nanofaas` and
`deploy/compose/compose.yaml`.

## Rollback rehearsal

The previous Java release and digest are recorded in
[the migration log](migration.md#previous-java-image). In a temporary
directory the rehearsal registered a synthetic EXTERNAL function at
4321 ms, stopped the old process and saved the catalog bytes. Each current
core server read its own copy, changed the timeout to 6789 ms and persisted
the change. After stopping the candidate, restoring the original bytes and
starting the old image, both probes were UP and the entire function response
matched the original. This passed for each server with both Linux image
variants on Docker Desktop. AMD64 ran on an ARM64 host.

The native host builds came from platform revision `174b85f`. The two
control-plane revisions, core recipe hashes and artifact checksums were
verified against the current candidate before running them. This exercise
does not certify a new full BOM, recovery of post-backup writes, managed
functions, LOCAL entries, or a live Kubernetes upgrade.

Before a real rollback, quiesce writes and ensure a single writer. Preserve
the failed volume for diagnosis. Restore the verified backup to a separate
claim, compare its checksum and inventory, then render the **previous**
chart with saved release values. The previous chart joins repository and
tag with a colon. Append the digest to the tag. This offline rehearsal used
the chart defaults and a synthetic claim.

```sh
set -eu
work=$(mktemp -d)
git -C "$JAVA_REPO" archive 2b8ba6b7a8f3212be7ea092fa55aa2da13ffab9d deploy/helm/nanofaas | tar -xf - -C "$work"
digest=sha256:0e1d4e1bbed608dbcc0cb7ad95d346272216c0fcc260b4cf05c7281d33eebbae
helm template rehearsal "$work/deploy/helm/nanofaas" --namespace nanofaas \
  --set-string "controlPlane.image.tag=v0.24.0@$digest" \
  --set-string controlPlane.persistence.existingClaim=rollback-copy > "$work/restore.yaml"
```

The rendered deployment used one replica, Recreate, the pinned image and
`/var/lib/nanofaas/functions.json` on the selected claim. Before switching
traffic, verify the target context and namespace, release values, storage,
health, function inventory and a representative invocation. If the restored
state differs, keep writes paused and reconcile changes from the preserved
volume. A Helm revision alone cannot restore the catalog.
