# Platform release

The platform owns the version, source pins, build matrix, registry and Helm
package. The Java and Rust repositories own their implementations. NanoLab can
supply optional QR results through JSON. The platform never imports NanoLab.

## Prepare the version

Run [Prepare release](../.github/workflows/release-prepare.yml) on platform
`main`. Leave `version` blank for the next minor, or supply an exact stable
version such as `0.25.1` or `1.0.0`. Use the same override across preparation
runs. The workflow compares Java, Rust and the functions catalog on `main`
and the adopted SDK pin against the latest reachable stable platform tag.
Fetch full history and tags for local use. Finish publishing that tag before
starting the next release.

The default run produces a `release-preparation` artifact with a plan and a
patch for each edited repository. Select `open_prs` to create review branches
and pull requests. This option needs a repository secret named
`RELEASE_PREPARE_TOKEN` with contents and pull request write access for the
affected repositories, plus workflow write access for Rust CI pin changes.
The default run needs no extra credentials.

| Plan phase | Next step |
| --- | --- |
| `unchanged` | No release inputs changed. Keep the existing versions and tags. |
| `sources` | Merge the source edits and rerun. Rust CLI compatibility updates follow the merged Java SHA when both repositories changed. |
| `platform` | Review the BOM, Helm chart and `release/images.yaml`. Merge the platform changes and rerun. |
| `ready` | Verify CI and tag the reviewed platform commit with `v` followed by the plan version. |

The same preparation is available locally with Python 3.12 and PyYAML.
Start from clean checkouts. Omit a source option to retain an unchanged
BOM pin. A changed pin requires its checkout. For SDK adoption use the
[separate SDK procedure](../README.md) first.

```sh
python -m release prepare --java ../java --rust ../rust \
  --functions ../functions --sdks ../sdks
```

Append `--apply` to write the next phase. Append `--version 0.25.1` to override
the calculated version. The CLI leaves commits, merges and tags to the caller.

## Which images change

Preparation compares the trees at the pinned commit and the candidate
commit. Documentation, tests, CI and reverted changes alone leave the
source version and image tags unchanged. A change to one implementation
in the catalog updates the complete catalog, including the warm-echo service.

| Changed input | Version and publication |
| --- | --- |
| Java control plane | Update Java, the chart's `appVersion`, and the JVM and native control-plane images. |
| Functions catalog | Advance the independent catalog version if needed. Publish every catalog image with the new platform tag and update the Helm demos. |
| SDK watchdog runtime | Publish the watchdog image when the adopted SDK changes `runtimes/watchdog/`. |
| Rust control plane | Update the Rust pin and check Java API compatibility. The Rust profile remains qualification-only. |
| Platform deployment, build or recipe | Advance the platform and chart version. Reuse unchanged images. |

`release/images.yaml` records the last platform version that published
each image family. The original `v0.25.0` tag predates this file and
published all three families. For example, after a Java-only `0.26.0`
release, the default control plane uses `v0.26.0` and the functions and
watchdog still use `v0.25.0`. The catalog's own package version is separate.

## Qualify the builds

Set repository variable `RELEASE_IMAGE_RECIPIENT` to the ASCII-armored GPG
public key before tagging. [Qualification](../.github/workflows/release-qualification.yml)
runs on tags and can be dispatched from main with an existing `release_tag`.
Use the same tag for retries. Each worker builds once, checks the local Docker
IDs, platform and file inventory, and uploads a report. A tag and the public
key are required to export encrypted images and staged files. Only workers
with new images upload encrypted archives. Each archive contains the selected
images and that worker's staged files. **Encrypted
artifacts expire after one day.** A missing export requires a new qualification.

The default, JVM, native and Rust profiles are checked on AMD64 and ARM64.
The Rust control-plane profile is for qualification. The existing public
inventory consists of 108 architecture tags, 54 two-platform indexes and
12 aliases for native indexes. No SDK image or floating `latest` tag is added.

For an offline check, export `release/images.yaml` (after v0.25.0),
`bom.yaml`, `deploy/helm/nanofaas` and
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
The plan separates new architecture tags, indexes and aliases from `reused`
references. Reused images receive no push, signature or SBOM. Helm uses the
verified signed index of the previous control plane when Java is unchanged.
With no new images, the job skips decryption and signing entirely.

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
Keep the plan, reports, digests and chart together with any signed predicate,
verification results and SBOMs for new images. Test the staged package on a fresh install and an
upgrade following the [Helm guide](helm-releases.md). Add the tested archive
to the website repository and merge its index with the published history.
The staged index contains this release alone. Website deployment, GitHub
release notes and changes to downstream CI pins are separate maintainer actions.
