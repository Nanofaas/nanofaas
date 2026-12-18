"""Keep selective verification conservative and exercise the real Git diff."""
import subprocess
import tempfile
import unittest
from pathlib import Path

import ci_matrix as ci


class MatrixTest(unittest.TestCase):
    def test_application_tests_need_the_app_suite_without_sparse_builds(self):
        root = "platform/control-plane/app/src/test/java/it/unimib/datai/nanofaas/controlplane/"
        test = root + "deployment/ReplicaStatusSnapshotTest.java"
        result = ci.plan([test, root + "CoreOnlyApiTest.java"])
        self.assertTrue(result["app_tests_only"])
        self.assertEqual(result["selection"], [])
        for path in ["platform/control-plane/app/src/testFixtures/java/SharedTest.java",
                     "platform/control-plane/app/src/test/resources/case.json",
                     root + "SharedHelper.java", "recipes/cli-core.yaml", "unknown"]:
            with self.subTest(path=path):
                self.assertEqual(ci.plan([path, test]), ci.plan(None))
        module = "platform/modules/async-queue/src/main/Change.java"
        self.assertEqual(ci.plan([test, module]), ci.plan([module]))
        for paths in (None, [], ["README.md"], [module], ["docs/note.md", test]):
            self.assertFalse(ci.plan(paths)["app_tests_only"])

    def test_docs_used_by_application_tests_are_not_descriptive_only(self):
        for name in ("slo", "quickstart", "example-function"):
            self.assertEqual(ci.plan([f"docs/{name}.md"]), ci.plan(None))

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


class JobScopeTest(unittest.TestCase):
    def test_merge_job_selection(self):
        app = "platform/control-plane/app/src/test/java/ExampleTest.java"
        tests = "platform/modules/offload/src/test/java/ExampleTest.java"
        for scope, paths in [
            ("docs", ["README.md"]), ("app", [app, "docs/note.md"]),
            ("module-tests", [tests, app]), ("modules", [tests, "platform/modules/offload/api/src/main/X.java"]),
            ("full", ["docs/quickstart.md"]), ("full", ["docs/examples/demo.md"]),
            ("full", [app, "platform/libs/scheduler/file"]), ("full", []), ("full", None),
        ]:
            with self.subTest(paths=paths):
                self.assertEqual(ci.scope(paths), scope)


    def test_special_compositions_are_not_ordinary_unit_tests(self):
        for name, mode in [
            ("OneShotLocalClusterE2eTest", "modules"),
            ("RuntimeHttpArtifactE2eTest", "modules"),
            ("ConcurrencyGovernorE2eTest", "queue-tests"),
            ("SyncConcurrencyControlE2eTest", "queue-tests"),
        ]:
            path, = Path("platform/modules").rglob(name + ".java")
            self.assertEqual(ci.scope([str(path)]), mode, name)
