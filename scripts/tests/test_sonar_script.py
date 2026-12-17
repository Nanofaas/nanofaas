import os
from pathlib import Path
import re
import shutil
import subprocess


REPO_ROOT = Path(__file__).resolve().parents[2]


def test_sonar_script_replaces_an_existing_container_instead_of_reusing_it():
    script = (REPO_ROOT / "scripts/sonar.sh").read_text()
    lifecycle = script.split("# --- Credentials", 1)[0]

    assert 'docker rm -f "$CONTAINER_NAME" >/dev/null 2>&1 || true' in lifecycle
    assert "Reusing running container" not in lifecycle


def sonar_dry_run(root, tmp_path):
    bin_dir = tmp_path / "bin"
    bin_dir.mkdir()
    for name in ("docker", "sonar-scanner", "cargo"):
        stub = bin_dir / name
        stub.write_text("#!/bin/sh\nexit 0\n")
        stub.chmod(0o755)
    return subprocess.check_output(
        ["bash", "scripts/sonar.sh", "--dry-run"], cwd=root, text=True,
        env=dict(os.environ, PATH=f"{bin_dir}:{os.environ['PATH']}"))


def test_rust_analysis_covers_every_tracked_cargo_manifest(tmp_path):
    output = sonar_dry_run(REPO_ROOT, tmp_path)
    run_rust = next(line for line in output.splitlines() if "-Dsonar.projectKey=nanofaas-rust" in line)
    listed = re.search(r"-Dsonar\.rust\.cargo\.manifestPaths=(\S+)", run_rust).group(1).split(",")
    sources = re.search(r"-Dsonar\.sources=(\S+)", run_rust).group(1).split(",")
    tracked = subprocess.run(
        ["git", "ls-files", "*Cargo.toml"], cwd=REPO_ROOT, capture_output=True, text=True, check=True
    ).stdout.split()

    assert sorted(listed) == sorted(tracked)
    assert all(any(manifest.startswith(source + "/") for source in sources) for manifest in tracked)


def test_sonar_with_host_sources_only(tmp_path):
    (tmp_path / "scripts").mkdir()
    shutil.copy(REPO_ROOT / "scripts/sonar.sh", tmp_path / "scripts")
    guest = tmp_path / "platform/modules/forecasting-wasm/guest"
    guest.mkdir(parents=True)
    (guest / "Cargo.toml").touch()
    commands = sonar_dry_run(tmp_path, tmp_path)
    assert set(re.findall(r"-Dsonar.projectKey=nanofaas-(\w+)", commands)) == {"java", "rust"}
    assert "-Dsonar.rust.cargo.manifestPaths=platform/modules/forecasting-wasm/guest/Cargo.toml" in commands
    assert "sdks/" not in commands and "functions/" not in commands and "runtimes/" not in commands
