"""Build a recipe after physically omitting every unselected optional project."""
import argparse
from io import BytesIO
from zipfile import ZipFile
import json
from pathlib import Path
import shutil
import subprocess
import tempfile
from xml.etree import ElementTree

from scheduler_artifact import check_direct_runtime, check_scheduler_artifact

ROOT = Path(__file__).resolve().parents[1]
SCHEDULER = Path("platform/libs/scheduler")
CASES = {
    "core": [],
    "core-absent": [],
    "config-only": ["runtime-config"],
    "forecast-only": ["forecasting"],
    "peers-only": ["p2p-discovery"],
    "offload-only": ["offload"],
    "offload-peers": ["offload", "p2p-discovery"],
    "offload-forecast": ["offload", "forecasting"],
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


def external_strategy_source(module):
    source = module / "src/main/java/sample/redisqueue/ExternalStrategy.java"
    write(source, """package sample.redisqueue;

import it.unimib.datai.nanofaas.executionruntimeapi.FunctionGeneration;
import it.unimib.datai.nanofaas.executionruntimeapi.SchedulingIndex;
import it.unimib.datai.nanofaas.executionruntimeapi.SchedulingStrategy;
import it.unimib.datai.nanofaas.executionruntimeapi.SchedulingTicket;
import it.unimib.datai.nanofaas.executionruntimeapi.TicketId;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Predicate;

public final class ExternalStrategy implements SchedulingStrategy {
    @Override
    public String id() { return "external-fifo"; }

    @Override
    public SchedulingIndex newIndex() {
        return new SchedulingIndex() {
            private final Map<TicketId, SchedulingTicket> queued = new LinkedHashMap<>();

            @Override
            public void add(SchedulingTicket ticket) {
                if (queued.putIfAbsent(ticket.id(), ticket) != null) {
                    throw new IllegalArgumentException("duplicate ticket " + ticket.id());
                }
            }

            @Override
            public void remove(TicketId id) { queued.remove(id); }

            @Override
            public SchedulingTicket select(Instant now, Predicate<FunctionGeneration> runnable) {
                return queued.values().stream().filter(ticket -> !ticket.notBefore().isAfter(now))
                        .filter(ticket -> runnable.test(ticket.generation())).findFirst().orElse(null);
            }

            @Override
            public void defer(TicketId id) {}

            @Override
            public int size() { return queued.size(); }

            @Override
            public void clear() { queued.clear(); }
        };
    }
}
""")
    return source


def verify_scheduler_failures(root, gradle):
    def rejected(reason, *args):
        result = subprocess.run([*gradle, *args, "assembleRecipe"], cwd=root,
                                text=True, capture_output=True)
        output = result.stdout + result.stderr
        assert result.returncode != 0 and ":scheduler:test" in output and reason in output, output

    # Start with a successful assembly so its reports are still present.
    rejected("missing successful suites", "-x", ":scheduler:test")
    rejected("test filters", ":scheduler:test", "--tests", "*PendingWorkStoreTest")
    rejected("test filters", ":scheduler:test", "--tests",
             "*PendingWorkStoreTest.reservationsFollowEntriesAcrossSubmitAndRepeatedSettlement")
    cli_only = subprocess.run([*gradle, "assembleRecipeCli", "-x", ":scheduler:test"], cwd=root)
    assert cli_only.returncode == 0

    runtime_build = root / "platform/control-plane/core/execution-runtime/build.gradle"
    original = runtime_build.read_text()
    try:
        write(runtime_build, original + "\ndependencies { implementation project(':scheduler') }\n")
        result = subprocess.run([*gradle, "verifyModuleContracts"], cwd=root,
                                text=True, capture_output=True)
        output = result.stdout + result.stderr
        assert result.returncode and ":execution-runtime reaches forbidden production projects" in output, output
        assert ":scheduler" in output, output
    finally:
        write(runtime_build, original)

    scheduler = root / SCHEDULER
    tests = scheduler / "src/test"
    disabled = tests.rename(scheduler / "disabled-tests")
    try:
        rejected("missing required test sources")
    finally:
        disabled.rename(tests)

    fixture = scheduler / "build.gradle"
    original = fixture.read_text()
    try:
        write(fixture, original + "\ntasks.named('test') { exclude '**/SchedulerArchitectureTest.class' }\n")
        rejected("test filters")
    finally:
        write(fixture, original)

    sources = {source: source.read_text() for source in tests.rglob("*Test.java")}
    try:
        for source, original in sources.items():
            declaration = f"class {source.stem} {{"
            assert declaration in original, source
            write(source, original.replace(declaration, f"@org.junit.jupiter.api.Disabled\n{declaration}", 1))
        rejected("missing successful suites")
    finally:
        for source, original in sources.items():
            write(source, original)

    required = next(tests.rglob("SchedulerArchitectureTest.java"))
    omitted = required.rename(required.with_suffix(".disabled"))
    try:
        rejected("missing required test sources")
    finally:
        omitted.rename(required)

    subprocess.run([*gradle, ":scheduler:test", "--tests", "*PendingWorkStoreTest"], cwd=root, check=True)


def successful_test_cases(project):
    results = project / "build/test-results/test"
    return [
        node.attrib["classname"].split("$", 1)[0]
        for xml in results.glob("TEST-*.xml")
        for node in ElementTree.parse(xml).iter("testcase")
        if not any(node.find(tag) is not None for tag in ("skipped", "failure", "error"))
    ]


def check_scheduler_suites(root, selected):
    scheduler = root / SCHEDULER
    passed = successful_test_cases(scheduler)
    java = scheduler / "src/test/java"
    required_suites = {".".join(source.relative_to(java).with_suffix("").parts)
                       for source in java.rglob("*Test.java")}
    passed_suites = set(passed)
    if not {"async-queue", "sync-queue"}.issubset(selected):
        excluded = {f"it.unimib.datai.nanofaas.scheduler.{suite}" for suite in (
            "SchedulerConformanceTest", "SchedulerModelTest", "SchedulerSwitchRaceTest"
        )}
        assert excluded.isdisjoint(passed_suites), (selected, excluded & passed_suites)
        required_suites -= excluded
    assert not (required_suites - passed_suites), (selected, required_suites - passed_suites)
    print(f"Scheduler ran {len(passed)} successful cases across {len(passed_suites)} suites", flush=True)


def check_optional_artifacts(root, selected):
    """Check the packaged application independently of the test classpath."""
    selected = set(selected)
    jar = root / "platform/control-plane/app/build/libs/app.jar"
    optional = {
        "runtime-config": "runtimeconfigapi/RuntimeConfigExtension",
        "forecasting": "forecastingapi/ForecastSource",
        "p2p-discovery": "p2papi/PeerEndpoint",
        "offload": "offloadapi/OffloadGateway",
        "sync-queue": "syncqueueapi/SyncAdmissionPolicy",
    }
    bridges = {
        "forecasting": ("forecasting.ForecastingRuntimeConfiguration", {"runtime-config"}),
        "sync-queue": ("syncqueue.SyncQueueRuntimeConfigAutoConfiguration", {"runtime-config"}),
        "offload": ("offload.OneShotConfiguration", {"forecasting", "p2p-discovery"}),
    }
    package = "it/unimib/datai/nanofaas/"
    imports = "META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports"
    owners = {package + name + ".class": [] for name in optional.values()}
    with ZipFile(jar) as app:
        entries = app.namelist()
        openapi = "META-INF/resources/openapi.yaml"
        assert entries.count(openapi) == 1, jar
        document = app.read(openapi).decode()
        one_shot = {"offload", *bridges["offload"][1]} <= selected
        assert ("/v1/admin/offload/one-shot/" in document) == one_shot, selected
        assert ("OneShotServiceProfile:" in document) == one_shot, selected
        assert ("With one-shot routing," in document) == one_shot, selected
        assert ("X-NanoFaaS-Execution-Node:" in document) == ("offload" in selected), selected
        assert sum(name.startswith("BOOT-INF/lib/core-services-") for name in entries) == 1, jar
        providers = any(module.endswith("-deployment-provider") for module in selected)
        assert sum(name.startswith("BOOT-INF/lib/container-deployment-runtime-")
                   for name in entries) == int(providers), jar
        for path in owners:
            owners[path].extend(["app"] * entries.count("BOOT-INF/classes/" + path))
        for name in entries:
            if not name.startswith("BOOT-INF/lib/") or not name.endswith(".jar"):
                continue
            with ZipFile(BytesIO(app.read(name))) as library:
                contents = library.namelist()
                for path in owners:
                    owners[path].extend([name] * contents.count(path))
        for module, marker in optional.items():
            locations = owners[package + marker + ".class"]
            assert len(locations) == int(module in selected), (module, locations)
            api = "p2p" if module == "p2p-discovery" else module
            assert all(name.startswith(f"BOOT-INF/lib/{api}-api-") for name in locations), locations
        for module, (suffix, needs) in bridges.items():
            if module not in selected:
                continue
            matches = [name for name in entries if name.startswith(f"BOOT-INF/lib/{module}-")
                       and not name.startswith(f"BOOT-INF/lib/{module}-api-")
                       and not name.startswith("BOOT-INF/lib/forecasting-wasm-")]
            assert len(matches) == 1, (module, matches)
            with ZipFile(BytesIO(app.read(matches[0]))) as impl:
                fqcn = "it.unimib.datai.nanofaas.modules." + suffix
                expected = int(needs <= selected)
                assert impl.namelist().count(fqcn.replace(".", "/") + ".class") == expected, fqcn
                assert impl.read(imports).decode().splitlines().count(fqcn) == expected, fqcn


def verify(case, root, flags):
    selected = CASES[case]
    def ignore(directory, names):
        excluded = {".nanofaas", ".git", ".gradle", ".gitnexus", ".idea", ".claude", "build", "target", "node_modules"}
        if case == "core-absent" and Path(directory) == ROOT / "platform":
            excluded.add("modules")
        for name in names:
            descriptor = Path(directory) / name / "module.properties"
            if descriptor.is_file() and not any(f"id={item}" in descriptor.read_text().splitlines() for item in selected):
                excluded.add(name)
        return excluded

    shutil.copytree(ROOT, root, symlinks=True, ignore=ignore)
    # The fixture excludes Git metadata. Reuse the pinned SDK checkout intact for offline verification.
    sdk = ROOT / ".nanofaas/sdk"
    if sdk.is_dir():
        (root / ".nanofaas").mkdir()
        (root / ".nanofaas/sdk").symlink_to(sdk, target_is_directory=True)
    if case == "core-absent":
        assert not (root / "platform/modules").exists()
    else:
        # Discovery of even one undeclared descriptor must break this fixture.
        write(root / "platform/modules/broken/build.gradle", "throw new GradleException('not selected')\n")
        write(root / "platform/modules/broken/module.properties", "schemaVersion=invalid\n")
    modules = selected
    if case == "fork":
        modules = [fixture(root, "redis-queue", "1.0.1"), fixture(root, "autoscaler", "3.2.0", "redis-queue")]
        strategy_module = root / modules[0]["path"]
        strategy_source = external_strategy_source(strategy_module)
        strategy_manifest = strategy_module / "build.gradle"
        module_build = strategy_manifest.read_text()
        strategy_build = module_build + (
            'dependencies { implementation platform("org.springframework.boot:spring-boot-dependencies:${springBootVersion}") }\n'
        )
        write(strategy_manifest, strategy_build + "dependencies { implementation project(':execution-runtime-api') }\n")
    recipe = {"schemaVersion": 2, "name": "sparse-" + case,
              "controlPlane": {"modules": modules, "build": {"mode": "jvm"}}, "cli": {"build": {"mode": "jvm"}}}
    write(root / "selection.yaml", json.dumps(recipe))
    gradle = ["./gradlew", *flags, "-PnanofaasRole=java", "-Precipe=selection.yaml"]
    subprocess.run([*gradle, "assembleRecipe"], cwd=root, check=True)
    with_engine = case == "fork" or bool({"async-queue", "sync-queue"} & set(selected))
    check_scheduler_artifact(root, with_engine, with_sync="sync-queue" in selected)
    check_optional_artifacts(root, selected)
    if with_engine:
        check_scheduler_suites(root, selected)
    else:
        assert not (root / SCHEDULER / "build/test-results/test").exists()
    if case in {"core", "core-absent"}:
        check_direct_runtime(root)
    report = json.loads((root / "build/recipes" / recipe["name"] / "distribution.json").read_text())
    assert report["requestedModules"] == report["effectiveModules"] == report["modules"]
    assert len(report["modules"]) == len(modules)
    if case != "fork":
        assert sorted(report["modules"]) == sorted(selected), report["modules"]
    assert {m["id"]: m["version"] for m in report["moduleSources"]} == {
        m: report["coreVersion"] for m in selected
    } | {m["id"]: m["version"] for m in modules if isinstance(m, dict)}
    if case == "queues":
        verify_scheduler_failures(root, gradle)
    if case == "fork":
        assert all("@" in identity for identity in report["modules"])
        assert all(m["revision"] for m in report["moduleSources"])
        skipped = subprocess.run([*gradle, "assembleRecipeCli", "-x", ":nanofaas-cli:test"],
                                 cwd=root, text=True, capture_output=True)
        assert skipped.returncode and "no successful module-owned tests executed" in skipped.stderr, skipped.stdout + skipped.stderr
        # Legacy external modules keep the engine. A declaration on each
        # selected origin permits omission. Switch twice without cleaning.
        for module in modules:
            write(root / module["path"] / "scheduler.properties", "providesStrategy=false\n")
        strategy_source.unlink()
        write(strategy_manifest, module_build)
        subprocess.run([*gradle, ":control-plane:bootJar"], cwd=root, check=True)
        check_scheduler_artifact(root, False)
        capability = root / modules[0]["path"] / "scheduler.properties"
        write(capability, "providesStrategy=invalid\n")
        invalid = subprocess.run([*gradle, "help"], cwd=root, text=True, capture_output=True)
        assert invalid.returncode and "providesStrategy" in invalid.stderr, invalid.stderr
        write(capability, "providesStrategy=true\n")
        external_strategy_source(strategy_module)
        write(strategy_manifest, strategy_build + "dependencies { implementation project(':scheduler-api') }\n")
        subprocess.run([*gradle, ":control-plane:bootJar"], cwd=root, check=True)
        check_scheduler_artifact(root, True)
        # A previous successful run cannot authorize another assembly after tests disappear.
        tests = root / "external/redis-queue/api/src/test"
        tests.rename(tests.with_name("disabled"))
        failed = subprocess.run([*gradle, "assembleRecipe"], cwd=root, text=True, capture_output=True)
        assert failed.returncode and "api/src/test/java" in failed.stderr, failed.stdout + failed.stderr


def verify_direct_selection(flags):
    """Check artifacts and test suites while unselected projects are installed."""
    gradle = ["./gradlew", *flags]
    subprocess.run([*gradle, "-PcontrolPlaneModules=async-queue", ":scheduler:test"], cwd=ROOT, check=True)
    check_scheduler_suites(ROOT, ["async-queue"])

    subprocess.run([*gradle, "-PcontrolPlaneModules=offload", ":control-plane-modules:offload:test"],
                   cwd=ROOT, check=True)
    offload = ROOT / "platform/modules/offload"
    passed = successful_test_cases(offload)
    package = "it.unimib.datai.nanofaas.modules.offload."
    assert package + "OffloadHeaderLossE2eTest" in passed, passed
    assert not list((offload / "build/test-results/test").glob("TEST-*.OffloadPressureE2eTest.xml"))

    selected = ["sync-queue", "forecasting", "offload"]
    subprocess.run([*gradle, "-PcontrolPlaneModules=" + ",".join(selected),
                    ":control-plane:bootJar"], cwd=ROOT, check=True)
    check_scheduler_artifact(ROOT, True, with_sync=True)
    check_optional_artifacts(ROOT, selected)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("case", choices=[*CASES, "direct-selection"])
    args, gradle_flags = parser.parse_known_args()
    if args.case == "direct-selection":
        verify_direct_selection(gradle_flags)
    else:
        with tempfile.TemporaryDirectory(prefix="nanofaas-selection-") as work:
            verify(args.case, Path(work) / "checkout", gradle_flags)
