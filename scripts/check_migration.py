"""Offline checks for repository and build evidence collected during cutover."""
from hashlib import sha256
from pathlib import Path
import re
import sys


REPOSITORIES = {
    "java": "nanofaas-control-plane-java",
    "rust": "nanofaas-control-plane-rust",
    "functions": "nanofaas-functions",
    "sdks": "nanofaas-sdks",
}


def legacy_java_pins(text):
    """Report literal legacy coordinates in consumer files selected for review."""
    pattern = re.compile(r"(?<![\w.-])nanofaas/nanofaas(?:\.git)?(?![\w.-])", re.I)
    return [n for n, line in enumerate(text.splitlines(), 1) if pattern.search(line)]


def check_sources(pins, expected_ids, endpoints):
    """Compare pre-move GitHub IDs with repository and commit lookups at final URLs."""
    if set(pins) != set(REPOSITORIES) or set(expected_ids) != set(REPOSITORIES):
        raise ValueError("Incomplete migration inventory")
    if len(set(expected_ids.values())) != len(REPOSITORIES):
        raise ValueError("Duplicate repository identity")
    for role, name in REPOSITORIES.items():
        url = f"https://github.com/Nanofaas/{name}"
        pin = pins[role]
        resolved = endpoints.get(url, {})
        if (pin.get("git") != url or type(expected_ids[role]) is not int
                or expected_ids[role] <= 0 or resolved.get("id") != expected_ids[role]
                or not re.fullmatch("[0-9a-f]{40}", pin["rev"])
                or resolved.get("sha") != pin["rev"]):
            raise ValueError(f"{role}: wrong repository URL, ID or revision")


def check_core(pins, reports, platform_sha):
    """Require clean core-only reports for the same platform revision."""
    if not re.fullmatch("[0-9a-f]{40}", platform_sha):
        raise ValueError("Expected full platform revision")
    for role in ("java", "rust"):
        report = reports.get(role, {})
        pin = pins[role]
        source = report.get("source", {})
        components = report.get("components", [])
        if (source.get("revision") != platform_sha or source.get("dirty") is not False
                or report.get("modules") != []
                or sorted(c["kind"] for c in components) != ["cli", "control-plane"]):
            raise ValueError(f"{role}: expected a clean core-only distribution")
        for component in components:
            actual = component.get("source", {})
            if (component.get("sdk") != role or actual.get("dirty") is not False
                    or actual.get("origin") != pin["git"]
                    or actual.get("revision") != pin["rev"]
                    or actual.get("version") != pin["version"]):
                raise ValueError(f"{role}: component differs from the BOM")


def check_rollback(expected_digest: str, manifest: Path):
    """Hash the unmodified registry response against an independently saved digest."""
    actual = "sha256:" + sha256(manifest.read_bytes()).hexdigest()
    if actual != expected_digest:
        raise ValueError("Rollback manifest differs from the recorded digest")


if __name__ == "__main__":
    if not sys.argv[1:]:
        raise SystemExit("Pass one or more Java consumer files to scan")
    blocked = False
    for filename in sys.argv[1:]:
        for line in legacy_java_pins(Path(filename).read_text()):
            print(f"{filename}:{line}: legacy Java coordinate")
            blocked = True
    sys.exit(int(blocked))
