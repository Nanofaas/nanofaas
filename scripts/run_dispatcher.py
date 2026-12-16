"""Exercise the platform-owned contract against two pinned, clean source trees."""
import argparse
from pathlib import Path
import subprocess

import yaml


ROOT = Path(__file__).resolve().parents[1]


def verify_checkout(path, pin):
    def git(*args):
        return subprocess.check_output(["git", "-C", path, *args], text=True).strip()
    if git("rev-parse", "HEAD") != pin["rev"] or git("status", "--porcelain"):
        raise ValueError(f"{path} must be a clean checkout of {pin['rev']}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("java", type=Path)
    parser.add_argument("sdks", type=Path)
    parser.add_argument("--plugin", type=Path)
    args = parser.parse_args()
    sources = yaml.safe_load((ROOT / "bom.yaml").read_text())["sources"]
    java, sdks = args.java.resolve(), args.sdks.resolve()
    verify_checkout(java, sources["java"])
    verify_checkout(sdks, sources["sdks"])
    command = [
        "./gradlew", "--max-workers=2", "-I", ROOT / "integration/dispatcher.init.gradle",
        f"-Dplatform.java={java}", f"-Dplatform.sdk={sdks}",
        f"-Dplatform.contract={ROOT / 'integration/java'}",
        f"-PplatformSdkVersion={sources['sdks']['version']}",
        ":dispatcher-contract:test", "--tests", "*DispatcherContractTest",
    ]
    if args.plugin:
        command.append(f"-PnanofaasPluginDir={args.plugin.resolve()}")
    subprocess.run(command, cwd=java, check=True)
    verify_checkout(java, sources["java"])
    verify_checkout(sdks, sources["sdks"])


if __name__ == "__main__":
    main()
