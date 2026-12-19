# Recipe-selected Java CLI Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [x]`) syntax for tracking.

**Goal:** Build the same Java CLI alone or alongside the recipe's server.

**Architecture:** Gradle selects module-owned client sources and generates static Picocli registration from the resolver's effective module IDs. Both targets stage the same JVM distribution.

**Tech Stack:** Java 25, Picocli, Gradle, JUnit, MockWebServer.

**Spec:** [NanoFaaS #367](https://github.com/Nanofaas/nanofaas-control-plane-java/issues/367)

## Global Constraints

Keep existing commands and SDKs compatible. CLI-only must work without Docker, server runtime, functions or services. Keep OpenAPI for contract checks. Use the published plugin 0.1.6.

## Review Focus

Check stale classes across alternating builds, duplicate command paths, endpoint prefixes, preservation of assembly outputs, and server-side one-shot disablement.

## 1. Baseline and composition

- [x] Run `./gradlew :nanofaas-cli:test :nanofaas-cli:distZip` on the unmodified tree. Version 0.24.0 ZIP measured 3,268,778 bytes.
- [x] In clients/cli/build.gradle select client source and test roots by effective recipe modules. Generate static registration for NanofaasCli.commandLine(). Reject conflicting Picocli registrations at build time.
- [x] Test core help, usage exit 2 with zero HTTP calls and absence of pilot classes after switching recipes without cleaning.

## 2. Offload client

- [x] Add module-owned command and mock tests in platform/modules/offload/cli. Use ControlPlaneClient.getJson(String) for one relative GET. Check JSON on stdout and exit 0, or a clear 404 diagnostic on stderr and exit 1.
- [x] Verify the operation against the OpenAPI fragment and run the packaged client against a matching Java server.

## 3. Companion Gradle plugin

- [x] Extend the v2 schema with optional cli.build.mode=jvm. Preserve legacy recipes. Wire assembleRecipeCli and opt-in assembleRecipe to :nanofaas-cli:distZip.
- [x] Test report contents, selected modules, output isolation and task graph in nanofaas-gradle-plugin.

## 4. Integration

- [x] Compare full and standalone command sets, inspect dependencies, record ZIP sizes and document reproduction in docs/recipes.md.
- [x] Document the cross-port command contract. Keep existing API modules compatible during migration.
- [ ] Verify against the Rust CLI when its equivalent becomes available.

## Local verification

- Core ZIP 3,269,279 bytes. Pilot ZIP 3,271,070 bytes. Full and standalone pilot ZIPs had identical SHA-256 digests.
- The CLI suite passed 211 tests with the existing one-shot-local-jvm recipe. The core suite also passed. A temporary duplicate fn registration failed in verifyCliCommands.
- Built cli-core, one-shot-local-jvm and cli-offload standalone with an unreachable Docker socket and an invalid recipeDocker path. Only common and the CLI appeared as application projects in the task graph.
- Started the staged Java server with its recipe config on loopback. The packaged CLI returned UNCONFIGURED and revision 0. The composed OpenAPI included getOneShotStatus.
- [x] Released plugin 0.1.6 and removed the local override from the recipe instructions.
- Plugin tests on macOS had the same 21 failing test names on the original checkout (277 tests) and the modified checkout (280 tests). All three added tests passed. Standalone assembly also succeeded with a host-native server recipe on macOS.

## Review follow-up

- [x] Reproduced two failures before fixing them. Running clean alongside assembleRecipeCli triggered server platform checks, and full assembly omitted the CLI from the components array.
- [x] Verified matching module lists, CLI metadata and ZIP bytes across standalone, full and host-native server recipes. The three plugin CLI tests passed. The same 21 plugin tests failed on the original and reviewed versions.
- [x] Verified on Ubuntu, published the plugin and updated the NanoFaaS version pin.

## Plugin test portability

- [x] Resolved all 21 baseline failures on macOS in RecipePluginTest. Fake image builders simulate Linux. The CLI-only regression explicitly simulates macOS and confirms validation still rejects host-native Linux images there.
- [x] Added a portable SHA-256 fallback for the Docker and Cargo fixtures and resolved temporary project paths through symlinks.
- [x] Ran `./gradlew check --rerun-tasks` in nanofaas-gradle-plugin on macOS. All 280 tests passed with zero skips, including every previously failing case. Plugin validation passed.

## Release verification

- [x] Merged [plugin PR 3](https://github.com/Nanofaas/nanofaas-gradle-plugin/pull/3) after Ubuntu CI passed. [Tag v0.1.6](https://github.com/Nanofaas/nanofaas-gradle-plugin/actions/runs/48946755360) passed verification and publication.
- [x] Resolved the plugin from the Portal without a composite build. Built core and offload ZIPs and compared the full and standalone pilot archives byte for byte.
- [x] Passed 211 CLI tests and 9 consumer build tests. WarmEchoAotTest models a Linux image host for its TestKit dry runs.
