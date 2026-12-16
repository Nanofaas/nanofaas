from hashlib import sha256
import json
from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts"))
from run_rust_sdk import verify_rust_core


class RustSdkArtifact(unittest.TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.binary = self.root / "nanofaas-control-plane"
        self.binary.write_bytes(b"server")
        self.rev = "a" * 40
        self.manifest = self.root / "artifact-manifest.json"
        self.data = dict(schemaVersion=1, sourceCommit=self.rev, effectiveModules=[],
                         requestedModules=[], binarySha256=sha256(b"server").hexdigest())

    def test_pinned_core(self):
        self.manifest.write_text(json.dumps(self.data))
        self.assertEqual(verify_rust_core(self.root, self.rev), self.binary)
        self.binary.write_bytes(b"other")
        with self.assertRaisesRegex(ValueError, "checksum"):
            verify_rust_core(self.root, self.rev)

    def test_reject_linked_manifest(self):
        other = self.root / "other.json"
        other.write_text(json.dumps(self.data))
        self.manifest.symlink_to(other)
        with self.assertRaisesRegex(ValueError, "manifest"):
            verify_rust_core(self.root, self.rev)

    def test_reject_wrong_source_and_selection(self):
        for key, value in (("sourceCommit", "b" * 40), ("effectiveModules", ["async-queue"]),
                           ("requestedModules", ["sync-queue"]), ("schemaVersion", 2),
                           ("schemaVersion", True)):
            with self.subTest(key=key):
                self.manifest.write_text(json.dumps({**self.data, key: value}))
                with self.assertRaises(ValueError):
                    verify_rust_core(self.root, self.rev)
