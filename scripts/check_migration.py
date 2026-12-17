"""Check one migration prerequisite at a time. Only 'sources' contacts GitHub."""
import argparse
import json
from hashlib import sha256
from pathlib import Path
import re
import subprocess

import yaml

from compare_profile import compare_profile
from run_profiles import verify_distribution

ROOT = Path(__file__).resolve().parents[1]


REPOSITORIES = {
    "java": "nanofaas-control-plane-java",
    "rust": "nanofaas-control-plane-rust",
    "functions": "nanofaas-functions",
    "sdks": "nanofaas-sdks",
}


def _legacy_pins(text, repository):
    """Find GitHub slugs and sibling checkouts without matching registry paths."""
    pattern = re.compile(
        r"(?:(?:\bgithub\.com[/:]|\braw\.githubusercontent\.com/|\brepos/|(?<![\w./-]))"
        r"(?:nanofaas|miciav)/|(?<![\w.-])\.\.[\\/])"
        + re.escape(repository) + r"(?:\.git)?(?![\w.-])", re.I)
    return [n for n, line in enumerate(text.splitlines(), 1) if pattern.search(line)]


def legacy_java_pins(text):
    """The original Java name will identify the platform after cutover."""
    return _legacy_pins(text, "nanofaas")


def github(path):
    raw = subprocess.check_output(["gh", "api", "--hostname", "github.com", path],
                                  text=True, timeout=30)
    return json.loads(raw)


def check_sources(pins, expected_ids):
    """Use only canonical API paths. Reject redirects even if the ID matches."""
    if set(pins) != set(REPOSITORIES) or set(expected_ids) != set(REPOSITORIES):
        raise ValueError("Incomplete migration inventory")
    missing = [key for key, value in expected_ids.items() if type(value) is not int or value <= 0]
    if missing:
        raise ValueError("Missing or invalid ID in migration inventory: " + ", ".join(missing))
    if len(set(expected_ids.values())) != len(REPOSITORIES):
        raise ValueError("Duplicate repository identity")
    for role, name in REPOSITORIES.items():
        full_name = f"Nanofaas/{name}"
        pin = pins[role]
        revision = pin["rev"]
        if (pin.get("git") != f"https://github.com/{full_name}"
                or not re.fullmatch("[0-9a-f]{40}", revision)):
            raise ValueError(f"{role}: expected canonical URL and full SHA")
        repo = github(f"repos/{full_name}")
        if repo["id"] != expected_ids[role] or repo["full_name"] != full_name:
            raise ValueError(f"{role}: unexpected GitHub ID or redirect")
        if github(f"repos/{full_name}/commits/{revision}")["sha"] != revision:
            raise ValueError(f"{role}: wrong commit")


def check_core(root, bom, revision):
    """Recheck the artifacts and the two live observations from a clean build."""
    profiles = []
    for role in ("java", "rust"):
        recipe = root / bom["profiles"]["core"][role]
        _, modules, _ = verify_distribution(root, recipe, role, bom["sources"][role], revision)
        path = root / "build/profiles" / f"{recipe.stem}.json"
        profile = json.loads(path.read_text())
        if profile["revision"] != revision:
            raise ValueError(f"{role}: wrong probe revision")
        if modules != [] or profile["modules"] != []:
            raise ValueError(f"{role}: expected a core-only distribution")
        profiles.append(path)
    failures = compare_profile(*profiles)
    if failures:
        raise ValueError("Core profile differences: " + ", ".join(failures))


def check_rollback(expected_digest: str, manifest: Path):
    """Hash the unmodified registry response against an independently saved digest."""
    actual = "sha256:" + sha256(manifest.read_bytes()).hexdigest()
    if actual != expected_digest:
        raise ValueError("Rollback manifest differs from the recorded digest")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("scan").add_argument("files", nargs="+", type=Path)
    commands.add_parser("sources")
    commands.add_parser("core").add_argument("checkout", type=Path)
    rollback = commands.add_parser("rollback")
    rollback.add_argument("digest")
    rollback.add_argument("manifest", type=Path)
    args = parser.parse_args()
    if args.command == "scan":
        found = False
        for file in args.files:
            text = file.read_text()
            hits = [(line, "Java") for line in legacy_java_pins(text)]
            hits.extend((line, "Rust") for line in _legacy_pins(text, "nanofaas-rust"))
            for line, role in sorted(hits):
                print(f"{file}:{line}: legacy {role} coordinate")
                found = True
        return int(found)
    if args.command == "rollback":
        check_rollback(args.digest, args.manifest)
        print("Manifest digest verified. Restore must be tested separately.")
        return 0
    bom = yaml.safe_load((ROOT / "bom.yaml").read_text())
    if args.command == "sources":
        check_sources(bom["sources"], json.loads((ROOT / "docs/repository-ids.json").read_text()))
        print("Verified canonical repository names, IDs and BOM commits")
    else:
        root = args.checkout.resolve()
        if (not (root / ".git").exists()
                or subprocess.check_output(["git", "status", "--porcelain"], cwd=root)
                or yaml.safe_load((root / "bom.yaml").read_text()) != bom):
            raise ValueError("Expected a clean platform checkout with the same BOM")
        revision = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=root, text=True).strip()
        check_core(root, bom, revision)
        print(f"Verified core artifacts and profiles at {revision}")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except (ValueError, KeyError, OSError, subprocess.SubprocessError, yaml.YAMLError) as exc:
        raise SystemExit(f"Migration check failed: {exc}") from exc
