# Java source retirement audit

**Hold removal.** The server and CLI can build without the bundled SDKs and
functions after two experimental Gradle changes. Java CI, native builds and
NanoLab source workflows still consume the old tree. No Java files were
removed from the repository.

## What was checked

The rehearsal on 2026-12-17 used the [historical revisions](migration.md#historical-inputs),
platform `a08f3dd`, NanoLab [#126](https://github.com/Nanofaas/nanolab/pull/126),
JDK 25 and the published Gradle plugin 0.1.9. The SDK checkout was the
release pin `392fd92`. The watchdog metadata change on main is separate.

- All 42 implementation directories and the warm-echo service match the
  paths recorded in the functions catalog's `tests/legacy.json`. Its
  inventory, recipe, SDK pin and CI suites passed 77 tests. The Java, SDK,
  functions and platform licenses matched byte for byte.
- A disposable export omitted 626 tracked files across `sdks`, `functions`,
  `services/java/warm-echo`, `runtimes/watchdog`, `tools/fn-init`,
  `scripts/fn-init.sh`, `libraries/java/{invocation-api,handler-api}` and
  `shared/java/logging-runtime`. The platform dispatcher replaced Java's
  integration project during the rehearsal.
- With both SDK properties supplied, unmodified settings still failed on
  the missing `:functions:java:binary-envelope` directory. Removing local
  project registrations in the export exposed a second failure at
  `gradle/module-contracts.gradle:50`. The traversal starts at two missing
  SDK projects and passes null to `addAll`.
- In the export only, removing that SDK-specific traversal and using the
  platform dispatcher allowed `verifyModuleContracts`, `:control-plane:bootJar`,
  `:nanofaas-cli:installDist` and `DispatcherContractTest` to pass offline.
  CLI help ran. The server JAR contained one invocation API and one logging
  runtime at 0.24.0. The release task graph resolved in a dry run. The full
  release, native images and deployments were not tested in this export.
- Separately, the platform suites in `tests` and `scripts/tests` passed
  103 tests and 14 subtests. The four Helm configuration cases ran against
  verified Rust core and async-queue plus sync-queue binaries at `5241dc28`
  on macOS ARM64. They render the chart and run `--dump-config` locally.

## Remaining work in dependency order

1. **Make the Java build independent of the bundled projects.** Provide a
   verified SDK checkout to standalone builds, CI, Gradle recipe consumers
   and native builders. Preserve a documented clean-clone command. Check
   `nanofaasProtocolSdkDir` and `nanofaasProtocolSdkRevision` together.
   At the Java BOM pin the dispatcher pulls in local `:sdks:java` and
   `:handler-api` while `:common` uses the external invocation API. This
   resolves two copies of the invocation API on the test classpath.
   The local Java candidate `c58825c` selects `sdk-java` from the same
   verified checkout. Its regression test found two copies of
   `InvocationRequest.class` before the fix and one afterwards. The dispatcher
   passed with both the bundled and external SDK and through the platform
   init script. The Java BOM pin has not changed.
   Transfer the SDK dependency boundary checks to the SDK catalog before
   removing their local traversal. Keep the server module checks intact.
2. **Move tests to their owners.** On intact Java, all eight
   `IssueCoverageTest` cases and the dispatcher passed. Without warm-echo,
   `issue001_structureExists` and `issue003_dockerfilesExist` failed.
   `tools/build-tests/build.gradle` requires the warm-echo build file even
   for `RepositoryModuleDescriptorsTest`. Move the warm-echo assertions and
   AOT test to functions and update the Java descriptor inventory.
   Of 19 tests in the four script suites below, six failed in the export
   and all passed on intact Java. Transfer API, lite image and JavaScript
   assertions to the catalogs and split native checks by artifact owner.
   Preserve the SDK corpus timeout adjustment documented in
   [61c9802](https://github.com/Nanofaas/nanofaas-sdks/commit/61c980215a2421dbd490078583e08e2e035259d0).
3. **Separate release and deployment inputs.** Java's `gitops.yml` builds
   the Rust one-shot binary for `RustPhysicalProxyTest` and its Docker image
   for JVM and native offload tests. Prepare the pinned functions catalog's
   `functions/one-shot-workload/rust` context, including its SDK inputs.
   Verify both the binary and the image before switching the jobs. Update
   `selected-java-modules.yml`, native scripts, logging checks, `pytest.ini`
   and the required CI jobs together. Keep the legacy release path pinned.
   Replace `scripts/fn-init.sh` with the [installable generator](https://github.com/Nanofaas/nanofaas-sdks/tree/392fd9213c0556d3888fd80d18b9914336bc5f67#generate-a-function).
4. **Resolve [NanoLab #127](https://github.com/Nanofaas/nanolab/issues/127).**
   Source discovery found 42 implementations in both the current Java tree
   and the CI pin, zero in a clean functions export and zero in the stripped
   Java export. The built-in fixture remained visible in all four cases.
   Directly reading the deployment manifests recovered every key and payload
   filename. Check local image selection for `figlet-exec`, `figlet-java`
   and `mlimage-python`. Migrate source-based validation, payload paths,
   Azure calibration and release commands before changing the CI pin.
5. **Repeat the [cutover checks](cutover.md#promotion-order).** Verify
   standalone builds, both control planes, deployed functions and the
   previous release recovery path before separate removal PRs. Keep each
   real NanoLab run subject to explicit approval.

## Recheck the Java dependencies

Use a clean Java checkout and a separate clean SDK checkout at the BOM
revision. Compare the standalone test classpath with the platform-owned
project. Use absolute paths and a Python environment with pytest and PyYAML.

```bash
cd "$JAVA_REPO"
sdk=(-PnanofaasProtocolSdkDir="$SDK_REPO" -PnanofaasProtocolSdkRevision=392fd9213c0556d3888fd80d18b9914336bc5f67)
task=(:dispatcher-contract:dependencies --configuration testRuntimeClasspath)
./gradlew "${sdk[@]}" "${task[@]}"
./gradlew "${sdk[@]}" :dispatcher-contract:test
./gradlew :dispatcher-contract:test
./gradlew "${sdk[@]}" -I "$PLATFORM_REPO/integration/dispatcher.init.gradle" \
  -Dplatform.java="$JAVA_REPO" -Dplatform.contract="$PLATFORM_REPO/integration/java" \
  -PplatformSdkVersion=0.24.0 "${task[@]}"
python3 -m pytest scripts/tests/test_{sdk_boundaries,javascript_example_dockerfiles,native_build_wrapper,release_gates}.py
```
