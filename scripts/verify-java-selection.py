"""Build a recipe after physically omitting every unselected optional project."""
import argparse
import json
from pathlib import Path
import shutil
import subprocess
import tempfile
from xml.etree import ElementTree

ROOT = Path(__file__).resolve().parents[1]
CASES = {
    "core": [],
    "async-only": ["async-queue"],
    "sync-only": ["sync-queue"],
    "queues": ["async-queue", "sync-queue", "runtime-config"],
    "k8s": "async-queue sync-queue runtime-config forecasting forecasting-wasm autoscaler concurrency-control offload p2p-discovery build-metadata k8s-deployment-provider".split(),
    "containerd": ["containerd-deployment-provider"],
    "container": ["offload", "forecasting", "p2p-discovery", "build-metadata", "container-deployment-provider"],
    "fork": [],
}


def write(file, text):
    file.parent.mkdir(parents=True, exist_ok=True)
    file.write_text(text, encoding="utf-8")


def fixture(root, module, version, dependency=None):
    """Two tiny source modules test identity, real API linking and all three test tasks."""
    directory = root / "external" / module
    package = "sample." + module.replace("-", "")
    write(directory / "module.properties", f"""schemaVersion=2
id={module}
version={version}
requires.core=>=0.24.0, <1.0.0
defaultEnabled=false
requires.strong={dependency or ''}
""")
    write(directory / "cli.properties", "noop=true\n")
    build = """plugins { id 'java-library' }
dependencies {
    testImplementation 'org.junit.jupiter:junit-jupiter:6.1.3'
    testRuntimeOnly 'org.junit.platform:junit-platform-launcher'
}
tasks.named('test') { useJUnitPlatform() }
"""
    write(directory / "api/build.gradle", build)
    build += "dependencies { implementation project(nanofaasModuleApi) }\n"
    if dependency:
        build += f"dependencies {{ implementation project(nanofaasRequiredApis['{dependency}']) }}\n"
    write(directory / "build.gradle", build)
    source = "sample.redisqueue.Contract" if dependency else "Contract"
    for folder, name, body, check in [
        ("api", "Contract", "public static int value() { return 7; }", "Contract.value() == 7"),
        ("", "Logic", f"static int value() {{ return {source}.value(); }}", "Logic.value() == 7"),
        ("cli", "CliNoop", "public static void register(CommandLine root) {}", ""),
    ]:
        path = Path(*package.split("."))
        imports = "import picocli.CommandLine; " if folder == "cli" else ""
        write(directory / folder / "src/main/java" / path / f"{name}.java",
              f"package {package}; {imports}public final class {name} {{ {body} }}\n")
        setup = ""
        if folder == "cli":
            setup = "var root = new picocli.CommandLine(picocli.CommandLine.Model.CommandSpec.create()); CliNoop.register(root); "
            check = "root.getSubcommands().isEmpty()"
        write(directory / folder / "src/test/java" / path / f"{name}Test.java",
              f"package {package}; class {name}Test {{ @org.junit.jupiter.api.Test void check() {{ "
              f"{setup}org.junit.jupiter.api.Assertions.assertTrue({check}); }} }}\n")
    return {"id": module, "version": version, "path": f"external/{module}"}


def verify_scheduler_failures(root, gradle):
    def rejected(*args):
        result = subprocess.run([*gradle, "assembleRecipe", *args], cwd=root,
                                text=True, capture_output=True)
        output = result.stdout + result.stderr
        assert result.returncode and ":scheduler:test — no successful" in output, output

    # Successful reports from the previous assembly cannot authorize a skipped test task.
    rejected("-x", ":scheduler:test")
    subprocess.run([*gradle, "assembleRecipeCli", "-x", ":scheduler:test"], cwd=root, check=True)

    scheduler = root / "platform/core/scheduler"
    tests = scheduler / "src/test"
    disabled = tests.rename(scheduler / "disabled-tests")
    try:
        rejected()
    finally:
        disabled.rename(tests)

    fixture = scheduler / "build.gradle"
    original = fixture.read_text()
    try:
        write(fixture, original + "\ntasks.named('test') { exclude '**/*' }\n")
        rejected()
    finally:
        write(fixture, original)


def check_scheduler_suites(root, selected):
    results = root / "platform/core/scheduler/build/test-results/test"
    passed = {
        node.attrib["classname"].split("$", 1)[0]
        for xml in results.glob("TEST-*.xml")
        for node in ElementTree.parse(xml).iter("testcase")
        if not any(node.find(tag) is not None for tag in ("skipped", "failure", "error"))
    }
    package = "it.unimib.datai.nanofaas.scheduler."
    assert package + "PendingWorkStoreTest" in passed, passed
    both = {"async-queue", "sync-queue"}.issubset(selected)
    for suite in ("SchedulerConformanceTest", "SchedulerModelTest", "SchedulerSwitchRaceTest"):
        assert (package + suite in passed) == both, (selected, suite, passed)


def verify(case, root, flags):
    selected = CASES[case]
    def ignore(directory, names):
        excluded = {".git", ".gradle", ".gitnexus", ".idea", ".claude", "build", "target", "node_modules"}
        for name in names:
            descriptor = Path(directory) / name / "module.properties"
            if descriptor.is_file() and not any(f"id={item}" in descriptor.read_text().splitlines() for item in selected):
                excluded.add(name)
        return excluded

    shutil.copytree(ROOT, root, symlinks=True, ignore=ignore)
    # Discovery of even one undeclared descriptor must break this fixture.
    write(root / "platform/modules/broken/build.gradle", "throw new GradleException('not selected')\n")
    write(root / "platform/modules/broken/module.properties", "schemaVersion=invalid\n")
    modules = selected
    if case == "fork":
        modules = [fixture(root, "redis-queue", "1.0.1"), fixture(root, "autoscaler", "3.2.0", "redis-queue")]
    recipe = {"schemaVersion": 2, "name": "sparse-" + case,
              "controlPlane": {"modules": modules, "build": {"mode": "jvm"}}, "cli": {"build": {"mode": "jvm"}}}
    write(root / "selection.yaml", json.dumps(recipe))
    gradle = ["./gradlew", *flags, "-Precipe=selection.yaml"]
    subprocess.run([*gradle, "assembleRecipe"], cwd=root, check=True)
    check_scheduler_suites(root, selected)
    report = json.loads((root / "build/recipes" / recipe["name"] / "distribution.json").read_text())
    assert report["requestedModules"] == report["effectiveModules"] == report["modules"]
    assert len(report["modules"]) == len(modules)
    if case != "fork":
        assert sorted(report["modules"]) == sorted(selected), report["modules"]
    assert {m["id"]: m["version"] for m in report["moduleSources"]} == {
        m: report["coreVersion"] for m in selected
    } | {m["id"]: m["version"] for m in modules if isinstance(m, dict)}
    if case == "core":
        verify_scheduler_failures(root, gradle)
    if case == "fork":
        assert all("@" in identity for identity in report["modules"])
        assert all(m["revision"] for m in report["moduleSources"])
        skipped = subprocess.run([*gradle, "assembleRecipeCli", "-x", ":nanofaas-cli:test"],
                                 cwd=root, text=True, capture_output=True)
        assert skipped.returncode and "no successful module-owned tests executed" in skipped.stderr, skipped.stdout + skipped.stderr
        # A previous successful run cannot authorize another assembly after tests disappear.
        tests = root / "external/redis-queue/api/src/test"
        tests.rename(tests.with_name("disabled"))
        failed = subprocess.run([*gradle, "assembleRecipe"], cwd=root, text=True, capture_output=True)
        assert failed.returncode and "api/src/test/java" in failed.stderr, failed.stdout + failed.stderr


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("case", choices=CASES)
    args, gradle_flags = parser.parse_known_args()
    with tempfile.TemporaryDirectory(prefix="nanofaas-selection-") as work:
        verify(args.case, Path(work) / "checkout", gradle_flags)
