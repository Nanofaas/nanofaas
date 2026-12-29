from pathlib import Path
import sys
import tempfile
import unittest

import yaml

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts"))
from compare_modules import compare_modules


class CompareModulesTest(unittest.TestCase):
    def setUp(self):
        directory = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.java = directory / "java"
        self.rust = directory / "rust"
        for root, provider in ((self.java, "providers/provider"), (self.rust, "provider")):
            self.module(root, provider, "provider", active=False)
            self.module(root, "queue", "queue", active=True)
            self.module(root, "config", "config", active=True)
            alternatives = "queue,config" if root == self.java else "config,queue"
            self.module(root, "offload", "offload", active=True, alternatives=alternatives)
            self.profile(root, "core", [])
            self.profile(root, "admin", ["queue", "config"] if root == self.java else ["config", "queue"])
            self.profile(root, "offload", ["offload", "provider", "queue"])

    def module(self, root, directory, module_id, *, active, alternatives=""):
        path = root / "platform/modules" / directory
        path.mkdir(parents=True, exist_ok=True)
        descriptor = (
            f"id={module_id}\ndefaultEnabled=false\nrequires.strong=\n"
            f"requires.oneOf={alternatives}\nrequires.weak=\nconflicts=\n"
            f"cli={str(active).lower()}\n"
        )
        if root == self.java and active:
            contribution = "extension=example.Command" if module_id == "offload" else "command=example.Command"
            (path / "cli.properties").write_text(contribution + "\n")
        (path / "module.properties").write_text(descriptor)
        return path

    def profile(self, root, name, modules):
        path = root / "recipes"
        path.mkdir(exist_ok=True)
        (path / f"cli-{name}.yaml").write_text(yaml.safe_dump({"controlPlane": {"modules": modules}}))

    def test_equivalent_layout_and_order(self):
        self.assertEqual(compare_modules(self.java, self.rust), [])

    def test_duplicate_id(self):
        self.module(self.rust, "duplicate", "queue", active=True)
        self.assertIn("duplicate module ID", "\n".join(compare_modules(self.java, self.rust)))

    def test_missing_dependency(self):
        self.module(self.rust, "offload", "offload", active=True, alternatives="queue,missing")
        self.assertIn("unknown module missing", "\n".join(compare_modules(self.java, self.rust)))

    def test_duplicate_dependency_is_rejected(self):
        self.module(self.java, "offload", "offload", active=True, alternatives="queue,queue")
        self.module(self.rust, "offload", "offload", active=True, alternatives="queue")
        self.assertIn("requires.oneOf contains duplicate module IDs",
                      "\n".join(compare_modules(self.java, self.rust)))

    def test_java_ignores_blank_dependency_entries(self):
        self.module(self.java, "offload", "offload", active=True, alternatives="queue, , config")
        self.assertEqual(compare_modules(self.java, self.rust), [])

    def test_rust_dependency_whitespace_is_rejected(self):
        for alternatives in ("queue, config", " queue,config", "queue ,config"):
            with self.subTest(alternatives=alternatives):
                self.module(self.rust, "offload", "offload", active=True, alternatives=alternatives)
                self.assertIn("requires.oneOf contains whitespace around a module ID",
                              "\n".join(compare_modules(self.java, self.rust)))

    def test_missing_or_conflicting_cli_metadata(self):
        descriptor = self.java / "platform/modules/queue/cli.properties"
        descriptor.unlink()
        self.assertIn("missing cli.properties", "\n".join(compare_modules(self.java, self.rust)))
        descriptor.write_text("command=example.Command\nnoop=true\n")
        self.assertIn("invalid CLI contribution", "\n".join(compare_modules(self.java, self.rust)))

    def test_disabled_cli_forbids_metadata(self):
        descriptor = self.java / "platform/modules/providers/provider/cli.properties"
        descriptor.write_text("noop=true\n")
        self.assertIn("cli=false forbids cli.properties", "\n".join(compare_modules(self.java, self.rust)))

    def test_enabled_cli_requires_a_real_contribution(self):
        descriptor = self.java / "platform/modules/queue/cli.properties"
        descriptor.write_text("noop=true\n")
        self.assertIn("invalid CLI contribution", "\n".join(compare_modules(self.java, self.rust)))

    def test_profile_drift(self):
        self.profile(self.rust, "admin", ["queue"])
        self.assertIn("cli-admin:", "\n".join(compare_modules(self.java, self.rust)))

    def test_core_must_remain_empty_even_when_both_select_an_inactive_module(self):
        for root in (self.java, self.rust):
            self.profile(root, "core", ["provider"])
        self.assertIn("cli-core: java: expected an empty", "\n".join(compare_modules(self.java, self.rust)))

    def test_profiles_must_cover_all_active_contributions(self):
        for root in (self.java, self.rust):
            self.profile(root, "admin", ["queue"])
        self.assertIn("active CLI contributions missing from profiles: config",
                      "\n".join(compare_modules(self.java, self.rust)))
