"""Check dispatcher, SDK classpath and Helm adapter rules against the pinned sources."""
import argparse
from pathlib import Path
import subprocess

import yaml

from pinned_sources import verify_checkout, verify_sdk_version


ROOT = Path(__file__).resolve().parents[1]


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
    verify_sdk_version(sdks, sources["sdks"])
    command = [
        "./gradlew", "--max-workers=2", "-I", ROOT / "integration/dispatcher.init.gradle",
        f"-Dplatform.java={java}", f"-PnanofaasProtocolSdkDir={sdks}",
        f"-PnanofaasProtocolSdkRevision={sources['sdks']['rev']}",
        f"-Dplatform.contract={ROOT / 'integration/java'}",
        f"-PplatformSdkVersion={sources['sdks']['version']}",
        ":dispatcher-contract:test",
        ":control-plane-modules:k8s-deployment-provider:test",
        "--tests", "*.PlatformAdapterRulesTest",
    ]
    if args.plugin:
        command.append(f"-PnanofaasGradlePluginDir={args.plugin.resolve()}")
    subprocess.run(command, cwd=java, check=True)
    verify_checkout(java, sources["java"])
    verify_checkout(sdks, sources["sdks"])


if __name__ == "__main__":
    main()
