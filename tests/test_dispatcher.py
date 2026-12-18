"""Exercise the platform to Java settings boundary without network access."""
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

import yaml

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "scripts"))
import run_dispatcher


class DispatcherInputs(unittest.TestCase):
    def setUp(self):
        work = Path(self.enterContext(tempfile.TemporaryDirectory())).resolve()
        self.pin = yaml.safe_load((ROOT / "bom.yaml").read_text())["sources"]["sdks"]
        self.sdk = work / "sdk path"
        self.sdk.mkdir()
        self.catalog = self.sdk / "catalog.yaml"
        self.catalog.write_text(yaml.safe_dump({"version": self.pin["version"]}))
        self.plugin = work / "plugin"
        self.verify = self.enterContext(patch.object(run_dispatcher, "verify_checkout"))
        self.run = self.enterContext(patch.object(run_dispatcher.subprocess, "run"))
        self.enterContext(patch.object(sys, "argv", ["run_dispatcher", str(work / "java"),
                                                     str(self.sdk), "--plugin", str(self.plugin)]))

    def test_pinned_server_libraries_and_java_plugin(self):
        run_dispatcher.main()
        args = self.run.call_args.args[0]
        self.assertIn(f"-PnanofaasProtocolSdkDir={self.sdk}", args)
        self.assertIn(f"-PnanofaasProtocolSdkRevision={self.pin['rev']}", args)
        self.assertIn(f"-PnanofaasGradlePluginDir={self.plugin}", args)
        start = args.index(":dispatcher-contract:test")
        self.assertEqual(args[start:start + 4], [
            ":dispatcher-contract:test",
            ":control-plane-modules:k8s-deployment-provider:test",
            "--tests", "*.PlatformAdapterRulesTest",
        ])
        self.assertEqual(self.verify.call_count, 4)

    def test_sdk_version_mismatch(self):
        self.catalog.write_text('{"version":"9.9.9"}')
        with self.assertRaisesRegex(ValueError, "SDK version"):
            run_dispatcher.main()
        self.run.assert_not_called()
