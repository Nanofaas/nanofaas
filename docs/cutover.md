# Repository cutover runbook

Status on 2026-12-18 — **hold**. Keep the current repository names.
All four [candidate inputs](migration.md#candidate-inputs) are public.
The control planes still use their original names. Verify the final URLs
without Git overrides before promotion. The temporary platform repository
exists. This migration has no production installations to restore.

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

1. **Check the inputs.** Match the [BOM and plugin](migration.md#candidate-inputs)
   to the component revisions. Verify the SDK and Go tags, catalog gitlink,
   deployment pins and locks. Check GitHub repository IDs independently.
   Temporary URL mappings support local checks only.
2. **Verify the candidate.** Check [all six selections](migration.md#static-java-release-profiles),
   the AMD64 JVM and native assemblies, the [ARM64 sample](../README.md#arm64-migration-sample),
   [host checks](migration.md#host-specific-checks), both contract profiles,
   reference deploys and NanoLab consumption. Reuse artifacts with matching
   inputs and provenance. Keep the original reports. Get approval for each
   live NanoLab run or retry.
3. **Preserve the previous setup.** Before removing copies or renaming hosts,
   obtain approval for the Java recovery tag. Verify the remote tag and the
   public NanoLab revision using [manual recovery](migration.md#manual-recovery).
   Stop if either is unavailable.
4. **Switch consumers.** Publish the candidate under the temporary platform
   name only with approval. Keep the Java mixed workflow until platform CI
   covers its checks. After adoption and the recovery tag, retire duplicates
   in separate PRs. Verify the affected standalone builds from clean clones.
   Review the [remaining references](migration.md#source-reference-audit)
   and [Java retirement checklist](java-retirement.md).
5. **Rename the two servers with approval.** Leave the old Java name vacant.
   Follow the [checkout instructions](#consumer-instructions-after-the-renames).
   Update remotes, CI, badges, image labels and historical links. Check each
   canonical name, ID, revision and tag without redirects or Git overrides.
6. **Verify before reusing the name.** Run the [migration checks](migration.md#check-the-migration-inputs)
   and the BOM CI against the final component URLs. Stop on any legacy Java
   reference, identity mismatch, missing consumer check or failed job.
7. **Rename the platform only with separate approval.** Confirm the platform
   retains ID 1499351215, distinct from Java, and recheck clean checkout
   and source resolution. Image publication requires separate authorization
   and [full qualification](../README.md#java-release-profiles) of the six
   official assemblies on the revision to publish.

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
