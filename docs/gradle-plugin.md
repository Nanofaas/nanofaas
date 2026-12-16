# NanoFaaS Gradle build plugin

Build composition is maintained in
[`Nanofaas/nanofaas-gradle-plugin`](https://github.com/Nanofaas/nanofaas-gradle-plugin).
Its README provides the installation tutorial, development instructions and Plugin
Portal release procedure.

## Build against the separate protocol libraries

During migration the ordinary build uses the bundled projects. To use
the SDK repository, pass both the checkout and its full Git revision.
Use a trusted, clean checkout and obtain the expected SHA independently.
The settings script checks both before including the build. The server
consumes `invocation-api` through common and `logging-runtime` directly.
The CLI inherits the invocation types. Function SDK builds remain separate.

```sh
./gradlew -PnanofaasProtocolSdkDir="$SDK_REPO" \
  -PnanofaasProtocolSdkRevision="$SDK_SHA" \
  :common:test :control-plane:bootJar :nanofaas-cli:installDist
```

Java uses `nanofaasGradlePluginVersion` for the published marker and
`-PnanofaasGradlePluginDir` for an explicit plugin checkout. Keep the
released default until the next marker is available.

## Ownership

| Location | Responsibility |
| --- | --- |
| External plugin repository | Module discovery and constraints, OpenAPI composition, recipe build logic, recipe v1/v2 JSON Schemas and plugin tests |
| `deploy/recipes/Dockerfile.jvm` and `Dockerfile.native` | NanoFaaS packaging and runtime-image policy |
| `tools/native-java/` and `scripts/install-graalvm.sh` | NanoFaaS native container builder and GraalVM installation |
| `tools/build-tests/` | Tests of NanoFaaS's actual module descriptors and warm-echo scripts |

The schemas are included in the plugin JAR; recipe validation reads them locally.
Dockerfiles are read from the consuming NanoFaaS checkout. Changing packaging
policy therefore does not require releasing the Gradle plugin.

## Versioned dependency

`settings.gradle` applies the **settings plugin**
`io.github.nanofaas.build`. Its version is pinned by
`nanofaasGradlePluginVersion` in the root `gradle.properties`. This checkout uses `0.1.8`.
Gradle resolves it from the Gradle Plugin Portal, with Maven Central available for
transitive dependencies. Java package names remain `it.unimib.datai.nanofaas.gradle`.

Version `0.1.2` introduced support for `build.native.maxHeap` and for the shared
Dockerfile used by one-shot Rust functions.

Version `0.1.3` records JVM recipes using `-Xint` as `interpreted` in build
metadata and distribution reports, instead of incorrectly labeling them `c2`.

Version `0.1.4` adds a Rust control plane to v2 recipes and delegates its build
to Cargo and `xtask`. The plugin uses the same Gradle assembly and publication
tasks for mixed distributions.

The old repository-local ID `it.unimib.datai.nanofaas.control-plane-modules` was not
published and is replaced by the organization-owned Portal namespace.
Module selectors, recipe formats and task names are unchanged.

The module-owned layout requires version `0.1.5` or later. This version discovers
nested module projects and tracks each selected OpenAPI fragment by module ID.
NanoFaaS sets `nanofaasExplicitModuleDependencies=true` so descriptors validate
module selection and Gradle build files declare dependencies on APIs.

Version `0.1.6` adds [recipe-selected Java CLI builds](recipes.md#recipe-selected-java-cli).
Use `assembleRecipeCli` for a standalone ZIP or the optional v2 `cli` field
to include the ZIP in full assembly.

Version `0.1.7` resolves [only the Java modules listed in a recipe](recipes.md#verify-a-java-selection).
It supports versioned external sources, checks module-owned tests during assembly
and records the resolved identities and versions in the distribution report.

Version `0.1.8` allows Rust recipe validation on non-Linux hosts. The plugin
checks host compatibility when packaging the Rust control-plane image.

## Work on both repositories

Clone the plugin beside NanoFaaS, then select the checkout explicitly:

```bash
git clone https://github.com/Nanofaas/nanofaas-gradle-plugin.git ../nanofaas-gradle-plugin
./gradlew validateRecipe -Precipe=recipes/local-demo.yaml \
  -PnanofaasGradlePluginDir=../nanofaas-gradle-plugin
./gradlew -p tools/build-tests test \
  -PnanofaasGradlePluginDir=../nanofaas-gradle-plugin
```

`nanofaasGradlePluginDir` accepts a relative path from the NanoFaaS root or an
absolute path. It replaces Portal resolution with a composite build of that
checkout, including the implementation dependency used by the build integration
tests. Ordinary builds do not depend on the presence of a sibling checkout.
For repeated development you can set the absolute path in your **user-level**
`~/.gradle/gradle.properties`; keep machine-specific paths out of repository files.

The plugin has its own wrapper and tests. Run them from the plugin checkout:

```bash
./gradlew build validatePlugins
./gradlew pmdMain
```

`./gradlew test` in NanoFaaS continues to run NanoFaaS's build integration tests;
the plugin's independent suite runs in its own CI. Do not run builds concurrently
when they compile into the same plugin checkout's `build/` directory.

## Plugin releases

The plugin repository publishes its own releases: a `v<version>` tag runs its CI,
which verifies the standalone build and published Maven marker, then publishes to
the Gradle Plugin Portal. No Portal credentials belong in NanoFaaS CI.

Pin a new release by updating `nanofaasGradlePluginVersion` and checking the real
recipes and `tools/build-tests` before merging. Until the release is available on
the Portal, use the checkout override above.
