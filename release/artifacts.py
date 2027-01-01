"""Fetch one successful qualification and recheck its exact worker artifacts."""

import json
import os
import re
import shutil
import subprocess
import tarfile
from hashlib import file_digest
from pathlib import Path
from tempfile import TemporaryDirectory
from zipfile import ZipFile

from scripts.check_release import verify_release
from scripts.check_release_matrix import REGISTRY, workers

from .changes import baseline
from .plan import REPOSITORY, export_refs, plan
from .versions import (
    CHART,
    FIRST_RELEASE,
    IMAGE_VERSIONS,
    ImageVersions,
    next_version,
    version_number,
)


def api(endpoint):
    return json.loads(subprocess.check_output(["gh", "api", f"repos/{REPOSITORY}/{endpoint}"]))


def check_run(run, tag, revision):
    push = run["event"] == "push" and run["head_branch"] == tag and run["head_sha"] == revision
    manual = run["event"] == "workflow_dispatch" and run["head_branch"] == "main"
    if (
        run["repository"]["full_name"] != REPOSITORY
        or run["head_repository"]["full_name"] != REPOSITORY
        or run["path"] != ".github/workflows/release-qualification.yml"
        or run["status"] != "completed"
        or run["conclusion"] != "success"
        or not (push or manual)
    ):
        raise ValueError("Expected successful release qualification on this tag or trusted main")


def download(artifact, output, files):
    if artifact["expired"] or not re.fullmatch("sha256:[a-f0-9]{64}", artifact.get("digest") or ""):
        raise ValueError(f"Expired or unverified artifact {artifact['name']}")
    with TemporaryDirectory() as tmp:
        path = Path(tmp) / "download.zip"
        with path.open("wb") as stream:
            subprocess.run(
                ["gh", "api", f"repos/{REPOSITORY}/actions/artifacts/{artifact['id']}/zip"],
                stdout=stream,
                check=True,
            )
        with path.open("rb") as stream:
            if "sha256:" + file_digest(stream, "sha256").hexdigest() != artifact["digest"]:
                raise ValueError(f"Artifact digest mismatch for {artifact['name']}")
        with ZipFile(path) as archive:
            if sorted(archive.namelist()) != sorted(files):
                raise ValueError(f"Unexpected files in {artifact['name']}")
            for name in files:
                with archive.open(name) as source, (output / name).open("xb") as target:
                    shutil.copyfileobj(source, target)


def extract_files(path, report, output):
    expected = [entry["path"] for row in report["components"] for entry in row["files"]]
    with tarfile.open(path, "r:gz") as archive:
        if (
            len(set(expected)) != len(expected)
            or sorted(archive.getnames()) != sorted(expected)
            or any(
                not member.isfile()
                or not member.name.startswith(("control-plane/", "functions/", "services/"))
                or ".." in Path(member.name).parts
                for member in archive
            )
        ):
            raise ValueError("Invalid worker file inventory")
        archive.extractall(output, filter="data")


def load_worker(root, revision, arch, flavor, folder, artifact):
    report = json.loads((folder / "distribution.json").read_bytes())
    with TemporaryDirectory() as tmp:
        stage = Path(tmp)
        download(artifact, stage, ["files.tar.gz.gpg", "images.tar.gz.gpg"])
        for name in ("files", "images"):
            path = stage / f"{name}.tar.gz"
            subprocess.run(
                [
                    "gpg",
                    "--batch",
                    "--pinentry-mode",
                    "loopback",
                    "--passphrase-fd",
                    "0",
                    "--output",
                    path,
                    "--decrypt",
                    str(path) + ".gpg",
                ],
                input=(os.environ.get("RELEASE_IMAGE_PASSPHRASE", "") + "\n").encode(),
                check=True,
            )
        extract_files(stage / "files.tar.gz", report, folder)
        images = stage / "images.tar.gz"
        with tarfile.open(images, "r:gz") as archive:
            manifest = archive.extractfile("manifest.json")
            actual = [tag for item in json.load(manifest) for tag in item["RepoTags"]]
            expected = export_refs(root, report)
            if sorted(actual) != sorted(expected):
                raise ValueError("Docker archive and worker tags disagree")
        subprocess.run(["docker", "image", "load", "--input", images], check=True)
    verify_release(root, revision, arch, flavor, REGISTRY, report["tag"], output=folder, loaded=set(expected))


def validate_selection(previous, predicate):
    """A manually edited tag list cannot republish an unchanged repository."""
    version = predicate["version"][1:]
    if version_number(version) <= version_number(previous.version):
        raise ValueError("Release tag does not advance the previous version")
    images = ImageVersions(**predicate["imageVersions"])
    pins = predicate["sources"]
    old = previous.bom["sources"]
    changed = set()
    for role, pin in pins.items():
        if pin["git"] != old[role]["git"]:
            raise ValueError(f"Unexpected {role} repository")
        if pin["rev"] == old[role]["rev"]:
            if pin != old[role]:
                raise ValueError(f"Version drift for unchanged {role}")
        elif role == "sdks" and images.watchdog == version:
            changed.add("watchdog")
        elif role in ("java", "functions") and pin["version"] != old[role]["version"]:
            next_version(old[role]["version"], pin["version"])
            changed.add(role)
    if images != previous.images.advance(changed, version):
        raise ValueError("Image versions disagree with the changed sources")


def fetch_plan(work, tag, run_id, qualifications=()):
    if not tag.startswith("v") or run_id < 1:
        raise ValueError("Expected vX.Y.Z and a positive qualification run ID")
    version_number(tag[1:])
    revision = api(f"commits/{tag}")["sha"]
    run = api(f"actions/runs/{run_id}")
    check_run(run, tag, revision)
    if (
        subprocess.check_output(["git", "rev-parse", f"refs/tags/{tag}^{{commit}}"], text=True).strip()
        != revision
    ):
        raise ValueError("Remote and local tag disagree")
    for commit in {revision, run["head_sha"]}:
        subprocess.run(["git", "merge-base", "--is-ancestor", commit, "HEAD"], check=True)
    root = work / "inputs"
    archive = work / "inputs.tar"
    inputs = ["bom.yaml", "recipes/release", CHART]
    if tag != f"v{FIRST_RELEASE}":
        inputs.append(IMAGE_VERSIONS)
    subprocess.run(["git", "archive", "-o", archive, revision, *inputs], check=True)
    with tarfile.open(archive) as source:
        if any(not (m.isfile() or m.isdir()) for m in source):
            raise ValueError("Unexpected platform input type")
        source.extractall(root, filter="data")

    data = api(f"actions/runs/{run_id}/artifacts?per_page=100")
    artifacts = {a["name"]: a for a in data["artifacts"]}
    if len(artifacts) != data["total_count"]:
        raise ValueError("Ambiguous qualification artifacts")
    for arch, flavor in workers(root):
        name = f"release-{arch}-{flavor}"
        (work / name).mkdir()
        download(artifacts[name], work / name, ["distribution.json"])
    result = plan(root, work, revision, tag, qualifications)
    if tag != f"v{FIRST_RELEASE}":
        validate_selection(baseline(Path.cwd(), revision + "^"), result["predicate"])
    result["predicate"].update(qualification=run["html_url"], workflowCommit=run["head_sha"])
    return result, artifacts


def load_workers(work, targets, artifacts):
    root = work / "inputs"
    revision = targets["predicate"]["sourceCommit"]
    for arch, flavor in workers(root):
        name = f"{arch}-{flavor}"
        if name in targets["workers"]:
            load_worker(root, revision, arch, flavor, work / f"release-{name}", artifacts[f"images-{name}"])
