# Java recipe composition

Baseline Java 848c84215, plugin ed16a30. The reference behaviour is Rust PR 16.
Do not publish a plugin or merge branches as part of this migration.

1. Audit the 13 descriptors, their public APIs and CLI source sets. Keep the existing Java command tree for non-recipe builds. Add explicit no-op extensions and runnable API tests including the empty contracts and provider variants.
2. Keep the contracts used by core and weak integrations available without checking out optional implementations. Keep each API project and its tests with the owning module. Make cross-module integration fixtures conditional on their actual participants.
3. Resolve only the declared entries before Gradle includes projects. Distinguish official names from explicit paths, pinned Git and versioned Maven ZIPs. Apply strong, one-of, weak and conflict constraints on resolved identities. Never substitute a queue implicitly.
4. Verify core, selected server, API and CLI tests before recipe assembly. Reject malformed or missing components, illegal dependencies, failed tests and empty suites. Record module versions, requested and effective identities and provenance.
5. Exercise sparse checkouts, missing and malformed modules, homonyms, a fork with an explicit queue dependency, and all 13 official modules across provider-compatible recipes. Recheck ordinary builds, Java and Rust recipe compatibility and OpenAPI. Keep infrastructure tests separate.
6. Review graph changes and test results. Push only at the end and open coordinated PRs. Record unresolved checks here.

## Verification record, 13 December 2026

- Each of the 13 official modules owns an API build and API tests, implementation tests and CLI tests. Seven contribute commands or extensions and six provide a tested no-op. The reserved async-queue and forecasting-wasm APIs have no public Java classes.
- The coordinated plugin is `9ce417e30d9611bbe2e63ebb321080dc6a724d75`. Its isolated `build validatePlugins` passed 309 tests. The host build passed all nine build-logic tests, 20 architecture and contract checks, Helm version alignment, and SpotBugs on the CLI and the five shared contracts. The ordinary CLI and repository checks also passed with Portal 0.1.6.
- Local JVM assembly passed with the core alone, cli-admin, the 11-module Kubernetes selection, Docker, containerd and the external fixture. The three standalone CLI archives passed the packaging and offline help checks. The sync-only queue configuration passed all five selected module suites, and offload passed without P2P, forecasting or either queue.
- The external fixture uses small Java test projects. It compiles the fork against the redis-queue API, checks the report, and rejects skipped CLI tests and missing API tests after a successful assembly. Git and Maven resolution were tested with local Git and ZIP fixtures. No live Redis server is involved.
- The host validated the Rust demo selection through xtask at Rust revision `124cbca`, with the Linux-only control-plane image omitted on macOS. No native release or live Kubernetes deployment was attempted. On non-Linux hosts the containerd suite uses a test client for the Linux epoll transport.
- CI uses the coordinated plugin checkout until the corresponding release is available. The Portal pin stays unchanged. The new workflow builds five independent selections with unselected directories removed and an invalid, undeclared descriptor in each checkout.
