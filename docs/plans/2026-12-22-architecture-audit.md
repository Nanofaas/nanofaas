# Architecture audit #20 Implementation Plan

> **For Claude:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task.

**Goal:** Reproduce and correct boundary failures in the nine review targets and verify control-plane parity.

**Architecture:** Keep policy with the module that owns the state. Compare Java and Rust through observable HTTP contracts and exercise provider failure and retry in module tests.

**Tech Stack:** Gradle, JUnit, Rust, Cargo, Python, pytest, OpenAPI.

---

## Baseline and verification

- [x] Isolate branches at Java 7f9375930, Rust ff1e179, plugin a4dfec9, NanoLab 59f276cf and platform 3f1e6a1. Count non-merge changes with `git log --no-merges --since=2026-11-21 --format=%h -- FILE`. Follow callers and inspect fault boundaries before changes.
- [ ] Java. In SchedulerEngine test a throwing observer followed by another expiration and verify the claim is released. In LocalManagedDeploymentProvider exercise simultaneous operation and cleanup errors. Isolate notification failures and retain cleanup evidence. Run focused Gradle tests in scheduler and local deployment modules.
- [ ] NanoLab. Fail reservation and collector shutdown in soak/runtime.py and one_shot/experiment.py. Check soak/acceptance.py with incomplete evidence. Run affected pytest suites, preserve restrictions on resume.
- [ ] Plugin. Test RecipeArtifacts with failed metadata inspection after successful push and duplicate platforms. Share receipt and cleanup policy only where identical. Run `./gradlew test`.
- [ ] Rust. Separate test lines from invocation/invocation.rs, bootstrap/startup_input.rs and http/api.rs. Trace expiry, parsing and mutation errors. Reproduce PATCH drift in catalog/registry.rs and HTTP tests. Validate before saving, check each managed provider and exercise failed application and retry. Run `cargo test -p nanofaas-control-plane` and provider tests with selected features.
- [ ] Platform. Exercise the same live probes against both implementations using scripts/core_contract.py and tests/test_profiles.py. Keep strict schema comparison. Run `python3 -m unittest discover -s tests`. Record remaining deployment limitations.
- [ ] Review each diff, graph analysis and test evidence. Record what stays together and why. Keep implementation commits separate from this report.
