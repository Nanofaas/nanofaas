# Repository cutover runbook

Status on 2026-12-17 — **hold**. Use the existing repositories and deployment.
All four [candidate inputs](migration.md#candidate-inputs) are public.
The control planes still use their original names. Verify the final URLs
without Git overrides before promotion. The temporary platform repository
exists and the production deployment is unchanged.

## Identity and ownership

| Current source | Destination under Nanofaas | Identity to retain | Migration work |
| --- | --- | --- | --- |
| nanofaas | nanofaas-control-plane-java | 1141798325 | Preserve Java issues, tags and releases. Keep the Java CLI here. |
| nanofaas-rust | nanofaas-control-plane-rust | 1479116423 | Keep the Rust CLI and the ID-based Java CI lookup. |
| nanofaas-sdks | Unchanged | 1499350484 | Own SDKs, invocation API, logging runtime, watchdog, runtime contracts and fn-init. |
| nanofaas-functions | Unchanged | 1499351224 | Own functions, services, fixtures, SDK gitlink and native locks. |
| nanofaas-platform | nanofaas | 1499351215 | Own BOM, combined recipes, cross-repository tests, Helm and Compose. |
| nanofaas-gradle-plugin | Unchanged | 1428135107 | Own plugin publication and recipe selection. |
| nanolab | Unchanged | 1311693206 | [Verified CLI distributions](migration.md#local-cli-comparison) landed in [#124](https://github.com/Nanofaas/nanolab/pull/124). Migrate the remaining checkout consumers before retirement. |

Do not infer ownership from a GitHub redirect. Before changing any remote,
check the repository ID, full name and commit. Compare the SDK and function repositories with the
IDs in [repository-ids.json](repository-ids.json) independently of the URLs
in the BOM. Verify the candidate Java, Rust and NanoLab SHAs on their
respective hosts before promotion.

## Promotion order

1. **Freeze the previous release.** Save the chart, release values, image
   digests, ready endpoints, registered function inventory and a consistent
   catalog backup for each installation. Prove restoration in isolation.
   Preserve deployments and historical commits throughout the transition.
2. **Verify the released plugin.** [Version 0.1.10](https://plugins.gradle.org/plugin/io.github.nanofaas.build/0.1.10)
   was published by the [release workflow](https://github.com/Nanofaas/nanofaas-gradle-plugin/actions/runs/50149810874).
   A fresh Gradle cache and empty local Maven repository resolved the marker
   and implementation. The JAR contained version 0.1.10, schema v3 and
   the native Dockerfile. Its SHA-256 was
   `df55586728ee54d7a9b9b6107ae2719a93eaca8905075693199d48466123e02f`.
   Keep multi-platform publishing disabled while [plugin #9](https://github.com/Nanofaas/nanofaas-gradle-plugin/issues/9) is open.
3. **Check plugin consumption.** Keep Java's `nanofaasGradlePluginVersion`,
   `nanofaasPluginVersion` in Rust, functions and platform, and the BOM's
   `pluginVersion` aligned. The SDK role owns its lifecycle separately.
   Validate all platform recipes from a fresh clone using the published
   release. Repeat with canonical component URLs once the repositories
   are available. Local Git mirrors can verify selection and compatibility
   but cannot prove upstream availability.
4. **Promote the catalogs in dependency order.** Check the repository IDs above.
   Run SDK CI, including scaffolding, before tagging. For version X,
   `vX` and `sdks/go/vX` must resolve to the same SDK commit. Check the gitlink,
   all 43 deploy pins, six Python and five Rust lock pairs, Go sums and
   npm integrity before accepting the functions commit. Run its CI and
   update both catalog pins in the platform together. Do not move existing
   release tags. If a candidate changes, rebuild the consumers.
5. **Migrate consumers under their current identities.** Use a temporary
   integration BOM or mirrors while the final names are unavailable.
   Prove the Java and Rust checks below and review the [remaining source
   references](migration.md#source-reference-audit). Resolve the
   [Java retirement blockers](java-retirement.md) and check the legacy release
   path against its original checkout before switching the CI pin. Keep existing copies until the new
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

The platform dispatcher passes the SDK path and full revision to Java
through `nanofaasProtocolSdkDir` and `nanofaasProtocolSdkRevision`.
Java rejects missing, mismatched and dirty inputs before including the SDK
build. Common consumes `io.github.nanofaas:invocation-api` and the app
consumes `io.github.nanofaas:logging-runtime`. The dispatcher resolves the published plugin by default.
An explicit `--plugin` passes `nanofaasGradlePluginDir` to Java. Standalone
Java fetches the pinned SDK into `.nanofaas/sdk` by default. For repeated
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

The host builds used in that rehearsal came from platform revision `174b85f`. The two
control-plane revisions, core recipe hashes and artifact checksums were
verified against the BOM at `52e53e8` before running them. This exercise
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
