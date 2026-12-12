# Recipe CLI migration implementation plan

**Goal** — Complete #367 for the seven public API modules. A build without a recipe keeps the existing command tree.

**Architecture** — Picocli registers selected module sources from Gradle descriptors. Client modules own paths, JSON, arguments, tests and extensions. Core owns shared transport and explicit hooks.

**Stack** — Java 25, Gradle, Picocli, JUnit and MockWebServer.

## Verification and implementation order

1. Expand clients/cli/src/test/java/it/unimib/datai/nanofaas/cli/CliCompositionTest.java. Run the core recipe and reproduce the unexpected enqueue and config registrations.
2. Move enqueue and its HTTP tests to platform/modules/async-queue/cli. Move control-plane config and its typed wire contracts to platform/modules/runtime-config/cli. Check the original command paths and exit codes.
3. Add a rejection hook to InvokeCommand and a sync-queue extension with a 429 wire test. Keep ordinary invocation available in core.
4. Add build-metadata, forecasting and p2p-discovery contributions with HTTP tests under each module. Register metadata lookup through control-plane info. Check the existing offload status contract.
5. Remove descriptor exemptions in clients/cli/build.gradle. Exercise recipes/cli-core.yaml, recipes/cli-admin.yaml and recipes/cli-offload.yaml in .github/workflows/gitops.yml. Run ./gradlew :nanofaas-cli:test assembleRecipeCli -Precipe=recipes/cli-core.yaml and repeat for each recipe. Check packaged classes and offline help.
6. Run ./gradlew :nanofaas-cli:test without a recipe. Document the commands and remaining dependencies in docs/recipes.md. Review the diff, run GitNexus change analysis and commit the isolated changes.
