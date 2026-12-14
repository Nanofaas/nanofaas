"""Print GitHub Actions matrix outputs. Missing base or shared inputs select all cases."""
import json
import os
import subprocess
from pathlib import Path
import runpy

# The verifier owns the sparse combinations, including the external fork.
CASES = runpy.run_path(str(Path(__file__).with_name("verify-java-selection.py")))["CASES"]
MODULES = {module for modules in CASES.values() for module in modules}


def changed_paths(base, cwd="."):
    if not base:
        return None
    diff = subprocess.run(
        ["git", "diff", "--no-renames", "--name-only", "-z", base, "HEAD", "--"],
        cwd=cwd, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
    )
    if diff.returncode:
        return None
    return [os.fsdecode(name) for name in diff.stdout.split(b"\0") if name]


def changed_modules(paths):
    if not paths:
        return None
    changed = set()
    for path in paths:
        if path == "README.md" or (path.startswith("docs/") and path.endswith(".md")):
            continue
        if not path.startswith("platform/modules/") or path.endswith("/module.properties"):
            return None
        relative = path.removeprefix("platform/modules/")
        directory, _, rest = relative.partition("/")
        if directory == "deployment-provider":
            provider = rest.partition("/")[0]
            directory = f"{provider}-deployment-provider"
        if directory not in MODULES:
            return None
        changed.add(directory)
    return changed


def plan(paths):
    changed = changed_modules(paths)
    selection = [name for name, modules in CASES.items()
                 if changed is None or changed.intersection(modules)]
    # Only this case builds with the unselected sources still present.
    if changed is None or changed:
        selection.append("direct-selection")
    return {"selection": selection}


if __name__ == "__main__":
    paths = changed_paths(os.environ.get("PR_BASE"))
    for name, entries in plan(paths).items():
        print(f"{name}={json.dumps(entries, separators=(',', ':'))}")
