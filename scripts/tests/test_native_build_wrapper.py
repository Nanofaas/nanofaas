from pathlib import Path


REPO_ROOT = Path(__file__).resolve().parents[2]
SCRIPT = REPO_ROOT / "scripts" / "native-build.sh"


def test_native_builds_leave_out_only_the_experimental_wasm_module() -> None:
    properties = (REPO_ROOT / "gradle.properties").read_text(encoding="utf-8")
    native = next(line.split("=", 1)[1] for line in properties.splitlines()
                  if line.startswith("nativeControlPlaneModules="))
    modules = {line.split("=", 1)[1]
               for path in (REPO_ROOT / "platform" / "modules").rglob("module.properties")
               if not {"build", "src"} & set(path.relative_to(REPO_ROOT).parts)
               for line in path.read_text(encoding="utf-8").splitlines() if line.startswith("id=")}
    # `all` without forecasting-wasm: the two local providers conflict with the default Kubernetes one.
    local_providers = {"container-deployment-provider", "containerd-deployment-provider"}
    assert set(native.split(",")) == modules - local_providers - {"forecasting-wasm"}
    for caller in ("scripts/native-build.sh", "scripts/native-java-image.sh"):
        text = (REPO_ROOT / caller).read_text(encoding="utf-8")
        assert "nativeControlPlaneModules" in text and "ontrolPlaneModules=all" not in text
        assert "CONTROL_PLANE_MODULES:-all" not in text


def test_native_build_uses_control_plane_wrapper() -> None:
    script = SCRIPT.read_text(encoding="utf-8")
    properties = (REPO_ROOT / "gradle.properties").read_text(encoding="utf-8")
    root_build = (REPO_ROOT / "build.gradle").read_text(encoding="utf-8")
    assert ":control-plane:nativeCompile" in script
    assert ":sdks:java:nativeTestCompile" in script
    assert ":services:java:warm-echo:nativeCompile" in script
    assert ":nanofaas-cli:nativeCompile" in script
    for function in (
        "word-stats",
        "json-transform",
        "roman-numeral",
        "figlet",
        "word-stats-lite",
        "json-transform-lite",
        "roman-numeral-lite",
    ):
        assert f":functions:java:{function}:nativeCompile" in script
    assert ":nanofaas-cli:nativeSmoke" in script
    assert "services/java/warm-echo/build/native/nativeCompile/warm-echo" in script
    assert ":function-runtime:nativeCompile" not in script
    assert "graalvmVersion=25.6.5.1" in properties
    assert "graalvmJavaVersion=25.0.5.1" in properties
    assert "graalvmVersion" in script
    assert "binaries.configureEach" in root_build
    # -O3 since the default was measured: 9,251 requests per second against
    # 8,398 for -Os where memory is not the constraint. The level is read from a
    # property, so the assertion is on the default the expression falls back to.
    assert "nativeOptimization') ?: '2'" in root_build

    sdk_build = (REPO_ROOT / "sdks" / "java" / "build.gradle").read_text(encoding="utf-8")
    warm_echo_build = (
        REPO_ROOT / "services" / "java" / "warm-echo" / "build.gradle"
    ).read_text(encoding="utf-8")
    cli_build = (REPO_ROOT / "clients" / "cli" / "build.gradle").read_text(encoding="utf-8")

    assert "org.graalvm.buildtools.native" in sdk_build
    # The level is configured once at the root; a per-project copy would drift.
    assert "nativeOptimization" not in sdk_build
    assert "nativeOptimization" not in warm_echo_build
    assert "nativeOptimization" not in cli_build


def test_native_cli_smoke_is_wired_to_the_native_binary() -> None:
    build = (REPO_ROOT / "clients" / "cli" / "build.gradle").read_text(encoding="utf-8")
    smoke = REPO_ROOT / "scripts" / "native-cli-smoke.py"
    reflection = (
        REPO_ROOT
        / "clients"
        / "cli"
        / "src"
        / "main"
        / "resources"
        / "META-INF"
        / "native-image"
        / "nanofaas"
        / "nanofaas-cli"
        / "reflect-config.json"
    )

    assert "nativeSmoke" in build
    assert "nativeCompile" in build
    assert smoke.is_file()
    assert "FunctionDetails" in reflection.read_text(encoding="utf-8")
