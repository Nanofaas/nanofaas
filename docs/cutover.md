# Repository cutover runbook

Status on 2026-12-19 — both control planes have their canonical names.
[Platform CI](migration.md#canonical-source-verification-on-2026-12-19)
passed on `main`. Keep the old Java name vacant until the consumer audit
and cleanup are complete. Use `--branch main` for the platform checkout.

## Identity and ownership

| Source before migration | Destination under Nanofaas | Identity to retain | Migration work |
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

1. Verify [repository identities](#identity-and-ownership), the [BOM and plugin](migration.md#candidate-inputs)
   and the [Java recovery tag and NanoLab commit](migration.md#manual-recovery).
   Stop if a source or recovery point is unavailable.
2. Follow the [checkout instructions](#consumer-instructions-after-the-renames).
   Check CI, badges, image labels, documentation and historical links against
   the [source reference audit](migration.md#source-reference-audit).
3. Confirm [all six selections](migration.md#static-java-release-profiles),
   the AMD64 JVM and native builds, the [ARM64 sample](../README.md#arm64-migration-sample),
   both server profiles, reference deployments and NanoLab consumers.
   Reuse matching evidence and repeat affected checks. Get approval for
   each live NanoLab run or retry.
4. Retire duplicates in separate PRs following the [Java checklist](java-retirement.md).
   Verify affected standalone builds from clean checkouts. Preserve Java CI
   coverage until equivalent platform checks are in place.
5. Run the [migration checks](migration.md#check-the-migration-inputs) and
   confirm platform CI on the selected revision. Stop on any stale Java
   reference, identity mismatch, missing consumer check or failed job.
6. Only with separate approval, rename the platform to `nanofaas`. Confirm
   ID 1499351215 and repeat source resolution from a new clone.
   Publishing images requires separate approval and [full qualification](../README.md#java-release-profiles)
   of all six assemblies on the release revision.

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
#389–#392. For projects using the published SDK, replace `scripts/fn-init.sh` with
`uv tool install "git+https://github.com/Nanofaas/nanofaas-sdks@${SDK_SHA}"`
using the verified full SDK SHA, then `fn-init greet --sdk python --out ./functions --yes`.
Use the platform checkout for `deploy/helm/nanofaas` and
`deploy/compose/compose.yaml`.
