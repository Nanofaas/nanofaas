# Java source retirement audit

The [Java repository](https://github.com/Nanofaas/nanofaas-control-plane-java)
builds the Java control plane and CLI. Use the [platform BOM](../bom.yaml)
for compatible source revisions. The rehearsal below records the former
monorepo and the recovery point.

## Current ownership

| Owner | Sources and checks |
| --- | --- |
| Java | Control plane, CLI, modules, source Dockerfile, raw Kubernetes manifests, rootless containerd, observability and Java recipes. The manifest regression checks prevent Helm and Compose from returning. |
| SDKs | Invocation API, logging runtime, language SDKs, watchdog and fn-init. Java resolves the pinned SDK in an external checkout. |
| Functions | Function implementations, warm-echo, workloads, fixtures, SDK gitlink and native locks. [Java #421](https://github.com/Nanofaas/nanofaas-control-plane-java/pull/421) retired the bundled catalog. |
| Platform | BOM, combined recipes, dispatcher and adapter integration tests, Helm and Compose. [Platform #26](https://github.com/Nanofaas/nanofaas/pull/26) covers deployment regressions before [Java #433](https://github.com/Nanofaas/nanofaas-control-plane-java/pull/433) removes the duplicates. |
| NanoLab | Operational workflows, provisioning and validation. [NanoLab #153](https://github.com/Nanofaas/nanolab/pull/153) separates the Java CLI build from the platform chart and supports historical release trees. |

For local Java development, build the image from the Java checkout and
set `NANOFAAS_CONTROL_PLANE_IMAGE` for [platform Compose](../deploy/compose/README.md).
Use [the platform chart](../deploy/helm/nanofaas/README.md) for Helm.
The [manual recovery procedure](migration.md#manual-recovery) retains
the original combined checkout for reproducing older deployments.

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

This reproduces the December 18 rehearsal against the historical revisions.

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
