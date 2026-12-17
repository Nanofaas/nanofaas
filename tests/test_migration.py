"""Offline rehearsal. Synthetic repository IDs must never be used for promotion."""
from copy import deepcopy
from hashlib import sha256
from pathlib import Path
import json
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

import yaml

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "scripts"))
from check_migration import check_sources, check_core, check_rollback, legacy_java_pins

PINS = yaml.safe_load((ROOT / "bom.yaml").read_text())["sources"]


def write_distribution(root, role, recipe, revision):
    recipe.parent.mkdir(exist_ok=True)
    recipe.write_text(role)
    output = root / "build/recipes" / recipe.stem
    report = {"source": {"revision": revision, "dirty": False}, "modules": [],
              "recipe": {"name": recipe.stem, "sha256": sha256(recipe.read_bytes()).hexdigest()},
              "components": []}
    pin = PINS[role]
    source = {"origin": pin["git"], "revision": pin["rev"], "version": pin["version"], "dirty": False}
    server = ["app.jar", "jvm.options", "launch.args"] if role == "java" else ["nanofaas-control-plane"]
    for kind, names in [("control-plane", server), ("cli", ["nanofaas"])]:
        files = []
        for name in names:
            path = output / kind / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(role)
            files.append({"path": f"{kind}/{name}", "sha256": sha256(path.read_bytes()).hexdigest()})
        report["components"].append({"kind": kind, "sdk": role, "source": source,
                                     "artifact": files[0]["path"], "files": files})
    (output / "distribution.json").write_text(json.dumps(report))


class MigrationTest(unittest.TestCase):
    def setUp(self):
        self.ids = {role: i for i, role in enumerate(PINS, 101)}
        self.endpoints = {}
        for role, pin in PINS.items():
            name = pin["git"].removeprefix("https://github.com/")
            self.endpoints[f"repos/{name}"] = {"full_name": name, "id": self.ids[role]}
            self.endpoints[f"repos/{name}/commits/{pin['rev']}"] = {"sha": pin["rev"]}
        self.read = self.enterContext(patch("check_migration.github", side_effect=self.endpoints.__getitem__))

    def test_redirect(self):
        current = "repository: Nanofaas/nanofaas-control-plane-java"
        self.assertEqual(legacy_java_pins(current), [])
        self.assertEqual(legacy_java_pins(
            current + "\nrepository: Nanofaas/nanofaas\n"
            "git ls-remote https://github.com/Nanofaas/nanofaas.git\n"
            "git@github.com:nanofaas/nanofaas.git"
        ), [2, 3, 4])
        legacy = deepcopy(PINS)
        legacy["java"]["git"] = "https://github.com/Nanofaas/nanofaas"
        with self.assertRaisesRegex(ValueError, "java"):
            check_sources(legacy, self.ids)
        self.read.assert_not_called()
        java = self.endpoints["repos/Nanofaas/nanofaas-control-plane-java"]
        with patch.dict(java, full_name="Nanofaas/wrong-name"), self.assertRaisesRegex(ValueError, "java"):
            check_sources(PINS, self.ids)
        with patch.dict(java, id=999), self.assertRaisesRegex(ValueError, "java"):
            check_sources(PINS, self.ids)

    def test_relative_java_checkout(self):
        commands = [
            'git -C ../nanofaas archive "$base" src',
            'git -C "$root/../nanofaas" show "$base:$file"',
            'python probe.py --sdk-root ../../nanofaas/sdks/python',
            r'git -C ..\nanofaas rev-parse HEAD',
            'git -C ../nanofaas-control-plane-java show HEAD',
            'git -C ../nanofaas-sdks status',
            'git -C "$JAVA_REPO" show HEAD',
            'git -C ../nanofaas-rust status',
        ]
        self.assertEqual(legacy_java_pins("\n".join(commands)), [1, 2, 3, 4])

    def test_legacy_java_owner_and_registry_are_distinct(self):
        lines = [
            "repository: miciav/nanofaas",
            "https://github.com/miciav/nanofaas/blob/main/README.md",
            "git@github.com:miciav/nanofaas.git",
            "https://api.github.com/repos/Nanofaas/nanofaas/commits",
            "ghcr.io/miciav/nanofaas/control-plane:v0.24.0",
            "ghcr.io/nanofaas/nanofaas/control-plane:latest",
            "repository: Nanofaas/nanofaas-control-plane-java",
            "github.com/Nanofaas/nanofaas-sdks/sdks/go",
        ]
        self.assertEqual(legacy_java_pins("\n".join(lines)), [1, 2, 3, 4])

    def test_scan_reports_both_hosts_and_preserves_line_numbers(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "checkout.txt"
            path.write_text("repository: miciav/nanofaas\n"
                            "repository: Nanofaas/nanofaas-rust\n"
                            "git -C ../nanofaas-rust status\n"
                            "git@github.com:Nanofaas/nanofaas-rust.git\n"
                            "repository: Nanofaas/nanofaas-control-plane-rust\n")
            command = [sys.executable, str(ROOT / "scripts/check_migration.py"), "scan", str(path)]
            result = subprocess.run(command, capture_output=True, text=True)
            self.assertEqual(result.returncode, 1)
            self.assertEqual(result.stdout.splitlines(), [
                f"{path}:1: legacy Java coordinate",
                f"{path}:2: legacy Rust coordinate",
                f"{path}:3: legacy Rust coordinate",
                f"{path}:4: legacy Rust coordinate",
            ])
            path.write_text("repository: Nanofaas/nanofaas-control-plane-rust\n")
            subprocess.run(command, check=True)

    def test_remote_lookups(self):
        with self.assertRaisesRegex(ValueError, "inventory"):
            check_sources(PINS, dict(self.ids, sdks=None))
        with self.assertRaisesRegex(ValueError, "Duplicate"):
            check_sources(PINS, dict(self.ids, sdks=self.ids["java"]))
        self.read.assert_not_called()
        check_sources(PINS, self.ids)
        self.assertEqual(self.read.call_count, 8)
        for role, pin in PINS.items():
            name = pin["git"].removeprefix("https://github.com/")
            commit = self.endpoints[f"repos/{name}/commits/{pin['rev']}"]
            with self.subTest(role=role), patch.dict(commit, sha="0" * 40):
                with self.assertRaisesRegex(ValueError, role):
                    check_sources(PINS, self.ids)

    def test_clean(self):
        with tempfile.TemporaryDirectory() as work:
            root = Path(work)
            profiles = root / "build/profiles"
            profiles.mkdir(parents=True)
            bom = yaml.safe_load((ROOT / "bom.yaml").read_text())
            revision = "a" * 40
            for role in ("java", "rust"):
                recipe = root / bom["profiles"]["core"][role]
                write_distribution(root, role, recipe, revision)
                profile = profiles / f"{recipe.stem}.json"
                profile.write_text(json.dumps({"revision": revision, "modules": []}))
            with patch("check_migration.compare_profile", return_value=[]) as compare:
                check_core(root, bom, revision)
                compare.assert_called_once()
                compare.return_value = ["http"]
                with self.assertRaisesRegex(ValueError, "http"):
                    check_core(root, bom, revision)
            with self.assertRaisesRegex(ValueError, "stale"):
                check_core(root, bom, "b" * 40)
            cli = root / "build/recipes/core-java/cli/nanofaas"
            dist = cli.parents[1] / "distribution.json"
            report = json.loads(dist.read_text())
            dist.write_text(json.dumps(dict(report, modules=["async-queue"])))
            with self.assertRaisesRegex(ValueError, "core-only"):
                check_core(root, bom, revision)
            dist.write_text(json.dumps(report))
            # Both probes must match the checkout even when they agree with one another.
            for profile in profiles.glob("*.json"):
                profile.write_text(json.dumps({"revision": "b" * 40, "modules": []}))
            with self.assertRaisesRegex(ValueError, "revision"):
                check_core(root, bom, revision)
            cli.write_text("changed")
            with self.assertRaisesRegex(ValueError, "invalid artifact"):
                check_core(root, bom, revision)
            cli.write_text("java")
            report["components"].append({"kind": "function"})
            dist.write_text(json.dumps(report))
            with self.assertRaisesRegex(ValueError, "one server"):
                check_core(root, bom, revision)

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
