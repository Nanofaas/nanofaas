from pathlib import Path


REPO_ROOT = Path(__file__).resolve().parents[2]


def test_java_container_images_target_java_25():
    # These JVM Dockerfiles jlink a minimal runtime (only the modules the jar actually uses)
    # from eclipse-temurin:25-jdk, and run it on the same distroless/base image the native
    # builds use — not the full stock JRE in gcr.io/distroless/java25-debian13.
    jlink_dockerfiles = [
        "services/java/warm-echo/Dockerfile",
        "runtimes/watchdog/Dockerfile.combined",
        "functions/java/word-stats/Dockerfile",
        "functions/java/json-transform/Dockerfile",
        "functions/java/roman-numeral/Dockerfile",
        "functions/java/figlet/Dockerfile",
        "tools/fn-init/src/fn_init/templates/java/Dockerfile.tmpl",
    ]
    for relative_path in jlink_dockerfiles:
        dockerfile = (REPO_ROOT / relative_path).read_text()
        assert "eclipse-temurin:25-jdk" in dockerfile
        assert "jlink" in dockerfile
        assert "gcr.io/distroless/base-debian13:nonroot" in dockerfile
        assert "gcr.io/distroless/java25-debian13:nonroot" not in dockerfile

    native_dockerfiles = [
        "functions/java/word-stats-lite/Dockerfile",
        "functions/java/json-transform-lite/Dockerfile",
        "functions/java/roman-numeral-lite/Dockerfile",
    ]
    for relative_path in native_dockerfiles:
        dockerfile = (REPO_ROOT / relative_path).read_text()
        assert "scripts/install-graalvm.sh" in dockerfile
        # `base` and not `cc` here, unlike the shared builder: these are compiled
        # with the serial collector, which is plain C and loads no libstdc++.
        assert "gcr.io/distroless/base-debian13:nonroot" in dockerfile

    native_build_files = [
        "services/java/warm-echo/build.gradle",
        "functions/java/word-stats/build.gradle",
        "functions/java/json-transform/build.gradle",
        "functions/java/roman-numeral/build.gradle",
        "functions/java/figlet/build.gradle",
        "tools/fn-init/src/fn_init/templates/java/build.gradle.tmpl",
    ]
    for relative_path in native_build_files:
        build_file = (REPO_ROOT / relative_path).read_text()
        assert "'BP_NATIVE_IMAGE': 'true'" not in build_file


def test_java_lite_images_copy_protocol_libraries_and_logging_runtime():
    required = {
        "COPY libraries/java/invocation-api/ invocation-api/",
        "COPY libraries/java/handler-api/ handler-api/",
        "COPY shared/java/logging-runtime/ logging-runtime/",
    }
    for name in ("word-stats-lite", "json-transform-lite", "roman-numeral-lite"):
        lines = (REPO_ROOT / "functions/java" / name / "Dockerfile").read_text().splitlines()
        missing = required.difference(lines)
        assert not missing, f"{name}: missing Docker instructions {sorted(missing)}"
        for line in lines:
            if line.startswith("COPY ") and "--from=" not in line:
                assert "shared/java/common/" not in line, f"{name}: unexpected dependency on common"
                for source in line.split()[1:-1]:
                    assert (REPO_ROOT / source).exists(), f"{name}: missing Docker COPY source {source}"


def test_watchdog_combined_image_copy_sources_exist_in_the_repository():
    text = (REPO_ROOT / "runtimes/watchdog/Dockerfile.combined").read_text()
    for line in text.splitlines():
        if not line.startswith("COPY ") or "--from=" in line:
            continue
        for source in line.split()[1:-1]:
            assert (REPO_ROOT / source).exists() or list(REPO_ROOT.glob(source)), \
                f"Missing Docker COPY source: {source}"
