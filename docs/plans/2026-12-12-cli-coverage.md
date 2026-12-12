# Public API coverage implementation plan

**Goal** — Cover the 36 public operations in the Java distribution and reconcile the contract with the Java runtime. Keep #367 open through review.

**Architecture** — The CLI composes Picocli commands and extensions from selected modules. Offload owns routing diagnostics, URI construction and the nine one-shot administration actions. Core provides HTTP transport and invocation metadata parsing. The Java server keeps its existing behavior.

**Stack** — Java 25, Picocli, Gradle, JUnit, MockWebServer and Python.

1. Reproduce the gaps from [the audit](../audits/2026-12-12-openapi-cli.md) with CLI tests. Verify status, offline help, exact paths, request bytes, revision conflicts, input rejection and exit codes.
2. Align openapi/core.yaml with observed 400 and 415 responses. Cover missing input, null input, raw bytes and base64 envelopes in contract tests.
3. Extend invoke and enqueue with repeated key/value metadata. Keep routing diagnostics opt-in on stderr for offload builds. Include retry hints on enqueue overload without retrying.
4. Implement events, config, profile, clock, drain, legacy prepare and v2 session actions in platform/modules/offload/cli. Upload original bytes for revisioned JSON and compute the profile digest over those bytes.
5. Exercise the packaged CLIs against a loopback recorder in scripts/verify-cli-api.py. Compare method and path with the public operation inventory, checking overlays separately. Update docs/recipes.md.
6. Run CLI tests, SpotBugs, ZIP verification for all three recipes, the plain CLI, Python checks, a full assembly comparison, and local server probes. Review changes and run GitNexus before committing. Push and open one PR only after local verification.
