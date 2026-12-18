"""Print GitHub Actions matrix outputs. Missing base or shared inputs select all cases."""
import json
import os
import subprocess
from pathlib import Path
import runpy

# The verifier owns the sparse combinations, including the external fork.
CASES = runpy.run_path(str(Path(__file__).with_name("verify-java-selection.py")))["CASES"]
MODULES = {module for modules in CASES.values() for module in modules}
# Declared as test inputs by platform/control-plane/app/build.gradle.
TEST_DOCS = {"docs/slo.md", "docs/quickstart.md", "docs/example-function.md"}


def app_test(path):
    return (path.startswith("platform/control-plane/app/src/test/java/")
            and path.endswith("Test.java"))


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


def descriptive(path):
    return path not in TEST_DOCS and (path == "README.md" or (
        path.startswith("docs/") and path.endswith(".md")
        and not path.startswith(("docs/experiments/", "docs/examples/"))))


def changed_modules(paths):
    if not paths:
        return None
    changed = set()
    for path in paths:
        if app_test(path) or descriptive(path):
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
    return {"selection": selection, "app_tests_only": bool(paths) and all(map(app_test, paths))}


def scope(paths):
    modules = changed_modules(paths)
    if modules is None:
        return "full"
    code = [p for p in paths if not descriptive(p)]
    if not code:
        return "docs"
    if not modules:
        return "app"
    if all(app_test(p) or ("/src/test/java/" in p and p.endswith("Test.java")) for p in code):
        # Gradle excludes one-shot-e2e from the normal test task. Queue governor
        # tests require separate async and sync selections even with all modules loaded.
        for path in code:
            if path.startswith("platform/modules/offload/") and Path(path).is_file():
                if "one-shot-e2e" in Path(path).read_text(encoding="utf-8"):
                    return "modules"
        if "concurrency-control" in modules:
            return "queue-tests"
        return "module-tests"
    return "modules"


if __name__ == "__main__":
    requested = os.environ.get("CHANGE_SCOPE", "run")
    if requested in ("reused", "docs"):
        mode, matrix = requested, {"selection": []}
    else:
        paths = changed_paths(os.environ.get("PR_BASE")) if requested == "run" else None
        mode, matrix = scope(paths), plan(paths)
    print(f"scope={mode}")
    for name, entries in matrix.items():
        print(f"{name}={json.dumps(entries, separators=(',', ':'))}")
