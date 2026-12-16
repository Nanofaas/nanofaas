"""Check warm Python dispatch through the Rust core built for the Helm probes."""
import argparse
from hashlib import file_digest
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile

import yaml

from pinned_sources import verify_checkout, verify_sdk_version


ROOT = Path(__file__).resolve().parents[1]


def verify_rust_core(artifact, revision):
    path = artifact / "artifact-manifest.json"
    if path.is_symlink() or not path.is_file():
        raise ValueError(f"Expected a regular Rust artifact manifest in {artifact}")
    manifest = json.loads(path.read_text())
    if (not isinstance(manifest, dict) or type(manifest.get("schemaVersion")) is not int
            or manifest["schemaVersion"] != 1 or manifest.get("sourceCommit") != revision
            or manifest.get("requestedModules") != [] or manifest.get("effectiveModules") != []):
        raise ValueError(f"Expected a core-only Rust build from {revision}")
    binary = artifact / "nanofaas-control-plane"
    if binary.is_symlink() or not binary.is_file():
        raise ValueError(f"Expected a regular Rust binary in {artifact}")
    with binary.open("rb") as stream:
        if file_digest(stream, "sha256").hexdigest() != manifest.get("binarySha256"):
            raise ValueError("Rust core checksum mismatch")
    return binary


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("rust", type=Path)
    parser.add_argument("sdks", type=Path)
    parser.add_argument("core", type=Path)
    args = parser.parse_args()
    sources = yaml.safe_load((ROOT / "bom.yaml").read_text())["sources"]
    rust, sdks = args.rust.resolve(), args.sdks.resolve()
    verify_checkout(rust, sources["rust"])
    verify_checkout(sdks, sources["sdks"])
    verify_sdk_version(sdks, sources["sdks"])
    sdk = sdks / "sdks/python"
    with tempfile.TemporaryDirectory() as work:
        venv = Path(work) / "venv"
        subprocess.run(["uv", "sync", "--locked", "--project", sdk], check=True,
                       env=dict(os.environ, UV_PROJECT_ENVIRONMENT=str(venv)))
        binary = verify_rust_core(args.core.resolve(), sources["rust"]["rev"])
        subprocess.run([sys.executable, "-B", rust / "scripts/check_sdk_python_local.py",
                        "--server-binary", binary, "--sdk-root", sdk, "--python", venv / "bin/python",
                        "--retries", "--idempotency"], cwd=work, check=True)
    verify_checkout(rust, sources["rust"])
    verify_checkout(sdks, sources["sdks"])


if __name__ == "__main__":
    main()
