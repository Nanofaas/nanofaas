# Platform release

The platform owns the version, source pins, build matrix, registry and Helm
package. The Java and Rust repositories own their implementations. NanoLab can
supply optional QR results through JSON. The platform never imports NanoLab.

## Prepare the version

Run these commands from a clean platform checkout with Python 3.12 and PyYAML.
Set `VERSION` to a new stable version without the leading `v`. Use the clean
Java and Rust checkout paths for `JAVA` and `RUST`. Run each step separately.

1. Run `python -m release prepare java "$VERSION" --root "$JAVA"`. Review,
   test and merge the Java, CLI and OpenAPI changes. Check out the merged
   Java commit intended for the release.
2. Run `python -m release prepare rust "$VERSION" --root "$RUST" --java "$JAVA"`.
   This updates the OpenAPI contract, its test and both Java compatibility pins.
   Review, test and merge. Check out the merged Rust commit.
3. Run `python -m release prepare platform "$VERSION" --java "$JAVA" --rust "$RUST"`.
   Review the two source revisions, platform and Java versions, chart metadata
   and demo image tags. Rust crate, function, SDK and plugin versions are independent.

Each command edits one working tree and leaves commits, PRs and tags to the
maintainer. Confirm that the pinned commits are available remotely and CI
passes before tagging the merged platform commit `vX.Y.Z`.

## Qualify the builds

Set repository variable `RELEASE_IMAGE_RECIPIENT` to the ASCII-armored GPG
public key before tagging. [Qualification](../.github/workflows/release-qualification.yml)
runs on tags and can be dispatched from main with an existing `release_tag`.
Use the same tag for retries. Each worker builds once, checks the local Docker
IDs, platform and file inventory, and uploads a report. A tag and the public
key are required to export encrypted images and staged files. **Encrypted
artifacts expire after one day.** A missing export requires a new qualification.

The default, JVM, native and Rust profiles are checked on AMD64 and ARM64.
The Rust control-plane profile is for qualification. The existing public
inventory consists of 108 architecture tags, 54 two-platform indexes and
12 aliases for native indexes. No SDK image or floating `latest` tag is added.

For an offline check, export `bom.yaml`, `deploy/helm/nanofaas` and
`recipes/release` from the exact trusted platform tag into `$INPUTS`.
Keep the original worker directories under `$REPORTS`.

```sh
python -m release plan --tag "v$VERSION" --revision "$REVISION" \
  --root "$INPUTS" --reports "$REPORTS"
```

Optionally run [NanoLab distribution qualification](https://github.com/Nanofaas/nanolab#verify-a-platform-distribution)
against the same worker's staged files and images. Pass each trusted JSON
result with `--qualification PATH` to the local `plan` or `promote` command.
The CLI checks the report, recipe, BOM, commit, image IDs and smoke outcome.
The hosted workflow uses the worker reports alone. An empty `qr` object records
that no external QR evidence was supplied.

## Publish from main

Protect the `release` GitHub environment with reviewers and restrict deployment
to main. Configure the following environment secrets.

| Secret | Purpose |
| --- | --- |
| `GHCR_TOKEN` | Token for `miciav` with package read and write access to the target repositories |
| `RELEASE_IMAGE_PRIVATE_KEY` | ASCII-armored private key matching the qualification recipient |
| `RELEASE_IMAGE_PASSPHRASE` | Passphrase if the decryption key requires one |
| `COSIGN_KEY`, `COSIGN_PASSWORD` | Cosign private key and password matching [the project public key](../release/cosign.pub) |

Dispatch [Publish release images](../.github/workflows/release-publish.yml) on
main with the tag and successful qualification run ID. Leave `confirm` empty
to obtain only `publication-plan`. To publish, repeat the exact tag in
`confirm`. Review the plan before approving the environment. The job compares
the plan checksum, verifies the downloaded GitHub artifacts, decrypts and
checks the workers again, and promotes image IDs without rebuilding.

For local operation use an isolated disposable Docker daemon, a trusted
platform checkout with full history and tags, GitHub CLI access, GPG with
the recipient key, Docker Buildx, Helm, Cosign and Syft. The workflow pins
the signing and SBOM tools. The following command only downloads reports.

```sh
python -m release promote --tag "v$VERSION" --run "$RUN_ID" --output "$NEW_DIR"
```

For a live local run authenticate Docker to GHCR, set the passphrase variables
and supply `--confirm "v$VERSION" --key "$KEY_FILE" --plan-sha256 "$PLAN_SHA256"`
with a new output directory. Take the checksum from the reviewed `plan.json`.
Use identical optional qualification inputs.

An interrupted publication may leave some tags published. Retry with the
same run and inputs. Existing tags must match the image ID or exact index
members. A conflict stops publication. The release signs and verifies each
unique repository digest with Cosign and attaches a separate SPDX SBOM.
Index SBOMs describe the AMD64 member. Both architecture SBOMs are also kept.

## Finish Helm distribution

Download `publication-evidence` and run `sha256sum -c SHA256SUMS` in it.
Keep the plan, reports, digests, signed predicate, verification results,
SBOMs and chart together. Test the staged package on a fresh install and an
upgrade following the [Helm guide](helm-releases.md). Add the tested archive
to the website repository and merge its index with the published history.
The staged index contains this release alone. Website deployment, GitHub
release notes and changes to downstream CI pins are separate maintainer actions.
