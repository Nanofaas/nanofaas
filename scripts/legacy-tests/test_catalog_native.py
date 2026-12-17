from pathlib import Path


REPO_ROOT = Path(__file__).resolve().parents[2]


def test_catalog_uses_shared_native_optimization():
    sdk_build = (REPO_ROOT / "sdks" / "java" / "build.gradle").read_text(encoding="utf-8")
    warm_echo_build = (
        REPO_ROOT / "services" / "java" / "warm-echo" / "build.gradle"
    ).read_text(encoding="utf-8")
    assert "org.graalvm.buildtools.native" in sdk_build
    # The level is configured once at the root; a per-project copy would drift.
    assert "nativeOptimization" not in sdk_build
    assert "nativeOptimization" not in warm_echo_build
