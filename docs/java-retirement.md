# Java source retirement audit

**Keep the bundled sources until their consumers have moved.** The server
and CLI build independently at the [candidate revisions](migration.md#candidate-inputs).
The full Java CI and some NanoLab source workflows still need the old tree.

## Rehearsal on 2026-12-18

The original experiment at platform `a08f3dd` needed Gradle edits.
[Java #394](https://github.com/Nanofaas/nanofaas-control-plane-java/pull/394) and
[Java #395](https://github.com/Nanofaas/nanofaas-control-plane-java/pull/395) landed before
the Java pin `f244bcd`. The current rehearsal used unmodified build files,
JDK 25, plugin 0.1.11, SDK `392fd92` and platform base `db51b16`.

- From a clean checkout, module checks, the server JAR, installed CLI,
  dispatcher and descriptor tests passed. A separate sparse checkout
  omitted 674 tracked files. The same builds and tests passed there,
  together with all eight `IssueCoverageTest` cases and CLI help.
  Both JARs contained exactly one invocation API and one logging runtime
  at 0.24.0. The dispatcher and SDK shared one `InvocationRequest.class`.
- Excluding all of `deploy/` instead failed `issue004_k8sManifestsExist`.
  Adding back only the six raw manifests under `deploy/k8s` fixed it.
  The platform owns Helm and Compose. Raw manifests, containerd-rootless,
  observability and deployment recipes have separate consumers. An absent
  directory in the sparse build does not prove that it can be deleted.
- The standalone Rust server and CLI built offline without an adjacent SDK
  or Java checkout. Both `--dump-config` and CLI help ran. This probe uses
  no optional modules. See [the deployment checks](migration.md#reference-deployments)
  for provider coverage.
- The catalog inventory matches 42 Java function paths plus warm-echo and
  all 45 original payload hashes. All 43 deployment pins match the BOM.
  With the public SDK submodule initialized, 91 catalog tests passed,
  including lock and inventory checks. The six component license files
  (Java, Rust, SDKs, functions, plugin and platform) matched byte for byte.

## Ownership and remaining consumers

| Area | Evidence and retirement condition |
| --- | --- |
| Java libraries | `:common` uses the external invocation API and the application uses the SDK logging runtime. The dispatcher uses the same SDK checkout. SDK 0.24.1 includes the boundary checks. Keep the Java module checks when removing the legacy traversal. |
| Integration | The platform runs the whole dispatcher project, including the classpath regression. The [platform workflow](https://github.com/Nanofaas/nanofaas/actions/runs/50468426665) exercised the candidate. Confirm coverage of each remaining consumer before removing the Java copy. |
| Functions and services | The catalog tests check lite images and JavaScript contexts. `scripts/test-warm-echo.py` checks the JVM JAR and native AOT task selection. Keep the legacy Gradle tasks for the existing source workflows. |
| One-shot workload | [Java #412](https://github.com/Nanofaas/nanofaas-control-plane-java/pull/412) selects functions `2585c38` for the host and both cluster jobs. Its gitlink matches SDK 0.24.1. The release binary built offline after preparing the workload from a clean checkout. |
| Java CI | `gitops.yml` still opts into `nanofaasLegacyCatalog`, runs the bundled language suites and uses `scripts/legacy-tests`. Review `pytest.ini`, native wrapper targets and generator consumers when switching these jobs. [Java #415](https://github.com/Nanofaas/nanofaas-control-plane-java/pull/415) retired the manual mixed distribution workflow after the platform replacement passed. |
| Deployment | Platform tests cover chart storage, non-root settings, JVM and native worker sizing, numeric and string rendering, callback removal, cAdvisor, EndpointSlices and logging. Keep the Java raw-manifest checks. The Java `AdapterRuleCoverageTest` searches ancestor directories for a chart. The platform now compares the provider output with its own chart explicitly. Verify the replacement in the removal PR before retiring the Java assertion. Reconcile the Java Compose source-build tests with the platform's image-based Compose tests. |
| NanoLab | [#128](https://github.com/Nanofaas/nanolab/pull/128) added standalone catalog discovery. [#130](https://github.com/Nanofaas/nanolab/pull/130) migrated additional consumers. [#131](https://github.com/Nanofaas/nanolab/pull/131) retained the Java fixture at `9cb4b94c` on its new host. Verify [#127](https://github.com/Nanofaas/nanolab/issues/127), including Azure calibration and release paths, before switching that fixture. |

In an isolated checkout without the Java chart, the old adapter test failed
to find the repository root. The platform test rejected an incorrect
`nanofaas_rps` alias in a temporary chart. Restoring the original values
file made it pass without a clean build. The Gradle task tracks the values
file as an input. Run the [platform checks](../README.md) with the
candidate Java and SDK revisions.

## Mixed distribution

Use the [plugin compatibility workflow](../.github/workflows/plugin-compatibility.yml)
with a full plugin commit SHA. Both jobs assemble the same
[v3 Rust demo](../recipes/local-demo-rust.yaml) from the platform BOM.
One uses the published plugin, the other uses the supplied plugin checkout.
Compare the recipe hash, component revisions, image IDs and executable
hashes in the uploaded reports. The [Platform BOM workflow](../.github/workflows/mixed-distribution.yml)
also exercises the demo and checks the provider.

The [historical Linux run](https://github.com/Nanofaas/nanofaas/actions/runs/50545948793)
verified the previous Java-root assembly with both plugin configurations
before Java #415. Its inputs and workflow are available in the Git history.

## Repeat the sparse check

Use a **new** clone outside any other checkout. Select the SDK revision in
the BOM in a separate clean checkout. Use absolute paths. Run the same
Gradle tasks in an intact clone for comparison. The first run may require
online Gradle dependency resolution.

```bash
git clone --no-checkout "$JAVA_REPO" java-minimal
cd java-minimal
git sparse-checkout set --no-cone '/*' '!/sdks' '!/functions' \
  '!/services/java/warm-echo' '!/runtimes/watchdog' '!/tools/fn-init' \
  '!/scripts/fn-init.sh' '!/libraries/java/invocation-api' \
  '!/libraries/java/handler-api' '!/shared/java/logging-runtime' \
  '!/deploy/*' '/deploy/k8s/'
git checkout --detach f244bcd3c10b962ec2f44bd7d80959985a26aad7
./gradlew -PnanofaasProtocolSdkDir="$SDK_REPO" \
  -PnanofaasProtocolSdkRevision=392fd9213c0556d3888fd80d18b9914336bc5f67 \
  verifyModuleContracts :control-plane:bootJar :nanofaas-cli:installDist \
  :dispatcher-contract:test :control-plane:test --tests '*IssueCoverageTest' \
  :nanofaas-build-tests:test --tests '*RepositoryModuleDescriptorsTest'
clients/cli/build/install/nanofaas-cli/bin/nanofaas --help
jar tf platform/control-plane/app/build/libs/app.jar | grep -E '/(invocation-api|logging-runtime)-'
```

This checks the selected tasks only. Run the full affected CI on each
removal PR. Follow the [cutover order](cutover.md#promotion-order) and
keep the [recovery revisions](migration.md#manual-recovery) available.
