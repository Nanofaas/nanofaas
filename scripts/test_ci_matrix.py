"""Keep selective verification conservative and exercise the real Git diff."""
import subprocess
import tempfile
import unittest
from pathlib import Path

import ci_matrix as ci


class MatrixTest(unittest.TestCase):
    def test_unknown_paths_and_shared_changes_run_everything(self):
        for path in ["platform/modules/unknown/src/x", "platform/control-plane/core/x",
                     "platform/libs/scheduler/x", ".github/workflows/ci.yml",
                     "platform/modules/async-queue/module.properties"]:
            with self.subTest(path=path):
                self.assertEqual(ci.plan([path, "platform/modules/offload/src/x"]), ci.plan(None))
        self.assertEqual(ci.plan([]), ci.plan(None))

    def test_docs_and_combined_changes(self):
        self.assertFalse(any(ci.plan(["README.md", "docs/note.md"]).values()))
        self.assertEqual(ci.plan(["docs/note.md", "platform/modules/offload/src/x"]),
                         ci.plan(["platform/modules/offload/src/x"]))
        self.assertEqual(ci.plan(["docs/fixture.json"]), ci.plan(None))

    def test_git_includes_both_sides_of_a_rename_and_handles_unavailable_base(self):
        with tempfile.TemporaryDirectory() as work:
            def git(*args):
                subprocess.run(["git", "-c", "user.name=CI", "-c", "user.email=ci@example.org",
                                *args], cwd=work, check=True)
            git("init", "-q")
            old = "platform/modules/offload/src/old file"
            new = "platform/modules/async-queue/src/new\nfile"
            for name in (old, new):
                (Path(work) / name).parent.mkdir(parents=True)
            (Path(work) / old).write_text("unchanged")
            git("add", ".")
            git("commit", "-qm", "base")
            git("mv", old, new)
            git("commit", "-qm", "rename")
            self.assertCountEqual(ci.changed_paths("HEAD^", work), [old, new])
            self.assertIsNone(ci.changed_paths("", work))
            self.assertIsNone(ci.changed_paths("missing", work))

    def test_full_and_sparse_cases(self):
        full = ci.plan(None)["selection"]
        self.assertEqual(set(full), {*ci.CASES, "direct-selection"})
        for descriptor in Path("platform/modules").rglob("module.properties"):
            module = next(line[3:] for line in descriptor.read_text().splitlines() if line.startswith("id="))
            result = ci.plan([str(descriptor.parent / "src/example.java")])["selection"]
            matches = {case for case, modules in ci.CASES.items() if module in modules}
            self.assertTrue(matches, module)
            self.assertEqual(set(result), matches | {"direct-selection"}, module)

    def test_provider_paths_and_multiple_owners(self):
        result = ci.plan(["platform/modules/deployment-provider/containerd/src/main/X.java",
                          "platform/modules/async-queue/src/test/Y.java"])
        self.assertEqual(set(result["selection"]),
                         {"async-only", "queues", "k8s", "containerd", "direct-selection"})
        self.assertEqual(ci.plan(["platform/modules/deployment-provider/README.md"]), ci.plan(None))
        self.assertEqual(ci.plan(["platform/modules/deployment-provider"]), ci.plan(None))

    def test_api_cli_and_shared_inputs(self):
        for path in ["api/schema", "cli/command", "tests/handler"]:
            with self.subTest(path=path):
                self.assertEqual(ci.plan(["platform/modules/async-queue/" + path]),
                                 ci.plan(["platform/modules/async-queue/src/file"]))
        for shared in ["platform/libs/scheduler/api/change", "platform/control-plane/core/api/file",
                       "platform/modules/async-queue/module.properties"]:
            self.assertEqual(ci.plan([shared]), ci.plan(None))

    def test_release_checks_are_read_only(self):
        workflow = Path(".github/workflows/selected-java-modules.yml").read_text()
        self.assertIn("tags: ['v*']", workflow)
        self.assertIn("contents: read", workflow)
        self.assertNotIn("docker push", workflow)
        self.assertNotIn("contents: write", workflow)
        self.assertIn("-PcontrolPlaneModules=all test", workflow)
