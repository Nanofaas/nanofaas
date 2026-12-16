# Migration status

The platform is a local candidate on `feat/platform-bom`. The current Java
repository still owns the original recipes, SDKs and deployment assets.
Do not reuse its URL or retire those copies until the final cutover checks
have passed. Revert to the existing Java checkout for the previous workflow.

## Candidate inputs

| Role | Repository after migration | Revision | Version |
| --- | --- | --- | --- |
| Java | nanofaas-control-plane-java | 69b42e4cd7da3886af261f5e420a807d3792c2d3 | 0.24.0 |
| Rust | nanofaas-control-plane-rust | ed294201f39ca452b07f9372ff59ae21b1843f4e | 0.1.0 |
| SDKs | nanofaas-sdks | 92014ed759f3953f5cc5a42eedcecd5fb6328338 | 0.24.0 |
| Functions | nanofaas-functions | 0e12d0288e9d523414e040c476ba9f63d60b3a53 | 0.1.0 |
| Gradle plugin | nanofaas-gradle-plugin | 3d288f2d534bdc92af20c66af4cff861da6b1ea4 | 0.1.9-SNAPSHOT |

The wrapper, license and seven legacy Java recipes come from the Java
repository. The v2 Rust demo comes from `recipes/gradle/local-demo-rust.yaml`
in the Rust repository. The core recipes are new. The BOM initially declares
only the core compatibility pair. A listed profile is a verification
requirement, not a claim that the pair has passed.

## Local validation

Use trusted clean clones with the candidate commits on reachable branches.
Set JAVA_REPO, RUST_REPO, SDK_REPO and FUNCTIONS_REPO to their absolute
paths. In a disposable shell without other Git config overrides, run the
following before the commands in the README. This keeps the original URLs
in the lockfiles and reports. The rewritten transport marks the artifacts as
local and prevents official publication.

```sh
export GIT_CONFIG_COUNT=4
export GIT_CONFIG_KEY_0="url.file://$SDK_REPO.insteadOf"
export GIT_CONFIG_VALUE_0=https://github.com/Nanofaas/nanofaas-sdks
export GIT_CONFIG_KEY_1="url.file://$JAVA_REPO.insteadOf"
export GIT_CONFIG_VALUE_1=https://github.com/Nanofaas/nanofaas-control-plane-java
export GIT_CONFIG_KEY_2="url.file://$RUST_REPO.insteadOf"
export GIT_CONFIG_VALUE_2=https://github.com/Nanofaas/nanofaas-control-plane-rust
export GIT_CONFIG_KEY_3="url.file://$FUNCTIONS_REPO.insteadOf"
export GIT_CONFIG_VALUE_3=https://github.com/Nanofaas/nanofaas-functions
```

## Local results on 2026-12-16

A disposable Git fixture at `db9f8d0112fc48f88047775d77ed45dd0d700449`
used the build files, BOM and recipes from this candidate with local mirrors.
This SHA identifies the test fixture only. All four Linux ARM64 builds
completed. The two clean core builds each fetched only their selected
server repository. The demo builds selected the same two modules and
the same two function implementations. All four cases in
`uv run --no-project --with pytest --with pyyaml pytest -q tests/assembly.py`
passed, including verification of all six local Docker image IDs.

**Core compatibility is blocked.** With fresh catalogs, both servers
returned HTTP 200 and `[]` for `GET /v1/functions` and both CLIs exited
successfully for `fn list`. Java advertises `/v1/functions/{name}/replicas`
in `/openapi.yaml` and Rust omits it. For `GET /v1/functions/missing/replicas`
both returned 404, with `FUNCTION_NOT_FOUND` in Java and `NOT_FOUND`
in Rust. The documents also disagree on the maximum for
`FunctionUpdateRequest.timeoutMs` (300000 in Java, absent in Rust).
Both servers accepted `PATCH /v1/functions/echo` with
`{"timeoutMs":300001}` and returned 200 with the new value. The Java
schema disagrees with that behavior.

The matrix runner exited 1 on this candidate. It reported 37 OpenAPI
paths with differences after excluding documentation metadata and examples,
the HTTP error-code mismatch for replicas, and the Java timeout violation.
These are comparison findings, not 39 independent defects. No profile
has been removed. The seven #389 fixture differences are tested separately.

The two real servers returned the marked 202 response with output `hello`
and both CLI lists included the same registered function. The Java dispatcher
test ran with the separate SDK checkout. The platform suite passed 71 tests
including Helm configuration probes with native Rust core and two-queue
artifacts. Both Helm deployments rendered the expected server images.
Both isolated Compose runs invoked the Java Lite word-stats image as
EXTERNAL and counted three words, two distinct. The Rust demo needs a
runtime adapter even for this case. Its default CLI was absent from the
image, so the isolated check supplied an Engine version and empty inventory
fixture. Managed container startup and recovery still require a dedicated
daemon. The deployment copies in Java remain in place.

## Pending release checks

- Verify composed OpenAPI documents, HTTP and CLI behavior for every paired
  profile. Keep the forecasting and P2P differences in Java issue #389 visible.
- Resolve Java issue #391 before releasing SDK templates. Update native pins
  together when changing SDK revision. Track extended function cases in #390.
- Check integration, deployment, component CI and migration of NanoLab #118.
  Keep multi-platform publication disabled until plugin issue #9 is resolved.
- Publish the plugin only with approval. Replace the development version in
  Gradle and the BOM together. Verify reachable component URLs and repository
  IDs, then record previous OCI digests and prove rollback before cutover.
