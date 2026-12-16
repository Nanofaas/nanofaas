"""Offline rehearsal. Synthetic repository IDs must never be used for promotion."""
from copy import deepcopy
from hashlib import sha256
from pathlib import Path
import sys
import tempfile
import unittest

import yaml

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "scripts"))
from check_migration import check_sources, check_core, check_rollback, legacy_java_pins

PINS = yaml.safe_load((ROOT / "bom.yaml").read_text())["sources"]


class MigrationTest(unittest.TestCase):
    def setUp(self):
        self.ids = {role: i for i, role in enumerate(PINS, 101)}
        self.endpoints = {
            pin["git"]: {"id": self.ids[role], "sha": pin["rev"]}
            for role, pin in PINS.items()
        }

    def test_redirect(self):
        current = "repository: Nanofaas/nanofaas-control-plane-java"
        self.assertEqual(legacy_java_pins(current), [])
        self.assertEqual(legacy_java_pins(
            current + "\nrepository: Nanofaas/nanofaas\n"
            "git ls-remote https://github.com/Nanofaas/nanofaas.git\n"
            "git@github.com:nanofaas/nanofaas.git"
        ), [2, 3, 4])
        check_sources(PINS, self.ids, self.endpoints)
        legacy = deepcopy(PINS)
        legacy["java"]["git"] = "https://github.com/Nanofaas/nanofaas"
        # Even a redirect that returns the original Java ID is unsafe.
        self.endpoints[legacy["java"]["git"]] = self.endpoints[PINS["java"]["git"]]
        with self.assertRaisesRegex(ValueError, "java"):
            check_sources(legacy, self.ids, self.endpoints)
        self.endpoints[PINS["java"]["git"]]["id"] = 999
        with self.assertRaisesRegex(ValueError, "java"):
            check_sources(PINS, self.ids, self.endpoints)

    def test_clean(self):
        reports = {}
        for role in ("java", "rust"):
            pin = PINS[role]
            source = {"origin": pin["git"], "revision": pin["rev"],
                      "version": pin["version"], "dirty": False}
            reports[role] = {
                "source": {"revision": "a" * 40, "dirty": False},
                "modules": [],
                "components": [{"kind": kind, "sdk": role, "source": source}
                               for kind in ("control-plane", "cli")],
            }
        check_core(PINS, reports, "a" * 40)
        with self.assertRaises(ValueError):
            check_core(PINS, reports, "b" * 40)
        reports["rust"]["components"].append({"kind": "function"})
        with self.assertRaisesRegex(ValueError, "rust"):
            check_core(PINS, reports, "a" * 40)
        for role, pin in PINS.items():
            with self.subTest(role=role):
                broken = deepcopy(self.endpoints)
                broken[pin["git"]]["sha"] = "0" * 40
                with self.assertRaisesRegex(ValueError, role):
                    check_sources(PINS, self.ids, broken)

    def test_rollback(self):
        with tempfile.TemporaryDirectory() as work:
            manifest = Path(work) / "manifest.json"
            original = b'{"schemaVersion":2,"layers":[]}'
            manifest.write_bytes(original)
            digest = "sha256:" + sha256(original).hexdigest()
            check_rollback(digest, manifest)
            with self.assertRaises(ValueError):
                check_rollback("latest", manifest)
            manifest.write_bytes(original + b"\n")
            with self.assertRaises(ValueError):
                check_rollback(digest, manifest)
