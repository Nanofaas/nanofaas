import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

from compare_recipe_cases import missing_cases


class MissingCasesTest(unittest.TestCase):
    def test_missing_case_with_unchanged_total(self):
        self.assertEqual(missing_cases({"a": "passed", "b": "passed"},
                                       {"a": "passed", "c": "passed"}), ["b"])

    def test_ignored_is_not_passed(self):
        self.assertEqual(missing_cases({"a": "passed"}, {"a": "ignored"}), ["a"])

    def test_additional_case_is_allowed(self):
        self.assertEqual(missing_cases({"a": "passed", "b": "ignored"},
                                       {"a": "passed", "c": "passed"}), [])


class CompareRecipeCasesCliTest(unittest.TestCase):
    script = Path(__file__).with_name("compare_recipe_cases.py").resolve()

    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.directory = Path(directory.name)

    def run_cli(self, *args):
        return subprocess.run([sys.executable, self.script, *args], text=True,
                              capture_output=True, check=False)

    def write(self, name, content):
        path = self.directory / name
        path.write_text(content, encoding="utf-8")
        return path

    def capture(self, name, *args, kind="direct"):
        path = self.directory / f"{name}.json"
        result = self.run_cli("capture", "--revision", name, "--recipe", "core", "--kind", kind,
                              "--output", path, *args)
        return path, result

    def test_capture_preserves_junit_identity_status_and_metadata(self):
        report = self.write("TEST-reports.xml", """<testsuites><testsuite name="example.Suite">
            <testcase classname="example.Suite" name="check[1]"/>
            <testcase classname="example.Nested" name="check[1]"><skipped/></testcase>
            <testcase classname="example.Suite" name="check[2]"><failure/></testcase>
            <testcase classname="example.Suite" name="check[3]"><error/></testcase>
            </testsuite></testsuites>""")
        manifest = self.write("manifest.yaml", "modules: [queue]\n")
        path, result = self.capture("abc", "--junit", ":core:test", report, "--feature", "queue",
                                    "--module", "queue", "--project", ":core", "--manifest", manifest)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(json.loads(path.read_text(encoding="utf-8")), {
            "schema": 1, "revision": "abc", "recipe": "core", "kind": "direct",
            "features": ["queue"], "modules": ["queue"], "projects": [":core"],
            "manifests": [{"path": str(manifest), "contents": "modules: [queue]\n"}],
            "cases": {
                '["example.Suite",":core:test","example.Suite#check[1]"]': "passed",
                '["example.Suite",":core:test","example.Nested#check[1]"]': "ignored",
                '["example.Suite",":core:test","example.Suite#check[2]"]': "failed",
                '["example.Suite",":core:test","example.Suite#check[3]"]': "failed",
            },
        })

    def test_cargo_capture_distinguishes_harnesses_and_ignores_rust_build_hash(self):
        log = self.write("cargo.log", """     Running unittests src/lib.rs (/tmp/build/deps/runtime-abc123def4560000)

running 2 tests
test engine::awaits_callback ... ok
test engine::on_error ... ignored, requires network

test result: ok. 1 passed; 0 failed; 1 ignored; 0 measured; 0 filtered out; finished in 0.00s

     Running tests/runtime.rs (/tmp/out/deps/runtime-dab125fa995620a1)

running 1 test
test engine::awaits_callback ... FAILED

test result: FAILED. 0 passed; 1 failed; 0 ignored; 0 measured; 0 filtered out; finished in 0.03s

   Doc-tests runtime

running 1 test
test src/lib.rs - (line 1) ... ok

test result: ok. 1 passed; 0 failed; 0 ignored; 0 measured; 0 filtered out; finished in 0.00s

running 1 test
test src/lib.rs - (line 4) - compile fail ... ok

test result: ok. 1 passed; 0 failed; 0 ignored; 0 measured; 0 filtered out; finished in 0.00s
""")
        path, result = self.capture("abc", "--cargo", log, kind="composed")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(json.loads(path.read_text(encoding="utf-8"))["cases"], {
            '["unittests","runtime (src/lib.rs)","engine::awaits_callback"]': "passed",
            '["unittests","runtime (src/lib.rs)","engine::on_error"]': "ignored",
            '["integration","runtime (tests/runtime.rs)","engine::awaits_callback"]': "failed",
            '["doc-tests","runtime","src/lib.rs - (line 1)"]': "passed",
            '["doc-tests","runtime","src/lib.rs - (line 4) - compile fail"]': "passed",
        })

    def test_rust_capture_accepts_standalone_harness(self):
        log = self.write("bin.log", """running 1 test
test engine::passes ... ok

test result: ok. 1 passed; 0 failed; 0 ignored; 0 measured; 0 filtered out; finished in 0.00s
""")
        path, result = self.capture("abc", "--rust", "core:runtime", log)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(json.loads(path.read_text(encoding="utf-8"))["cases"], {
            '["libtest","core:runtime","engine::passes"]': "passed",
        })

    def test_cargo_capture_rejects_incomplete_harness(self):
        log = self.write("cargo.log", """     Running unittests src/lib.rs (/tmp/build/deps/runtime-abc123def4560000)

running 2 tests
test engine::passes ... ok
""")
        path, result = self.capture("abc", "--cargo", log)
        self.assertEqual(result.returncode, 2, result.stderr)
        self.assertIn("summary", result.stderr)
        self.assertFalse(path.exists())

    def test_cargo_capture_rejects_missing_case_lines_even_with_summary(self):
        log = self.write("cargo.log", """     Running unittests src/lib.rs (/tmp/build/deps/runtime-abc123def4560000)

running 2 tests
test engine::passes ... ok
test result: ok. 2 passed; 0 failed; 0 ignored; 0 measured; 0 filtered out; finished in 0.00s
""")
        path, result = self.capture("abc", "--cargo", log)
        self.assertEqual(result.returncode, 2, result.stderr)
        self.assertIn("case counts", result.stderr)
        self.assertFalse(path.exists())

    def test_capture_rejects_duplicate_case_identity(self):
        report = self.write("TEST-duplicate.xml", """<testsuite name="S">
            <testcase classname="S" name="check"/>
            <testcase classname="S" name="check"/>
            </testsuite>""")
        path, result = self.capture("abc", "--junit", ":core:test", report)
        self.assertEqual(result.returncode, 2, result.stderr)
        self.assertIn("duplicate case", result.stderr)
        self.assertFalse(path.exists())

    def test_compare_applies_one_to_one_rename_and_allows_addition(self):
        base_report = self.write("TEST-base.xml", """<testsuite name="S">
            <testcase classname="S" name="old"/>
            </testsuite>""")
        candidate_report = self.write("TEST-candidate.xml", """<testsuite name="S">
            <testcase classname="S" name="new"/>
            <testcase classname="S" name="extra"/>
            </testsuite>""")
        base, before = self.capture("base", "--junit", ":core:test", base_report)
        candidate, after = self.capture("next", "--junit", ":core:test", candidate_report)
        self.assertEqual(before.returncode, 0, before.stderr)
        self.assertEqual(after.returncode, 0, after.stderr)
        result = self.run_cli("compare", base, candidate)
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertEqual(json.loads(result.stdout)["missing"], ['["S",":core:test","S#old"]'])
        result = self.run_cli("compare", base, candidate, "--rename",
                              '["S",":core:test","S#old"]', '["S",":core:test","S#new"]')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(json.loads(result.stdout), {
            "missing": [],
            "process_regression": False,
            "renames": {'["S",":core:test","S#old"]': '["S",":core:test","S#new"]'},
        })

    def test_compare_rejects_rename_collision_with_unchanged_case(self):
        report = self.write("TEST-cases.xml", """<testsuite name="S">
            <testcase classname="S" name="first"/>
            <testcase classname="S" name="second"/>
            </testsuite>""")
        base, before = self.capture("base", "--junit", ":core:test", report)
        candidate, after = self.capture("next", "--junit", ":core:test", report)
        self.assertEqual(before.returncode, 0, before.stderr)
        self.assertEqual(after.returncode, 0, after.stderr)
        result = self.run_cli("compare", base, candidate, "--rename",
                              '["S",":core:test","S#first"]', '["S",":core:test","S#second"]')
        self.assertEqual(result.returncode, 2, result.stderr)
        self.assertIn("collision", result.stderr)

    def test_process_only_records_exit_status(self):
        base, before = self.capture("base", "--process-exit-code", "0", kind="process")
        candidate, after = self.capture("next", "--process-exit-code", "7", kind="process")
        self.assertEqual(before.returncode, 0, before.stderr)
        self.assertEqual(after.returncode, 0, after.stderr)
        result = self.run_cli("compare", base, candidate)
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertEqual(json.loads(result.stdout), {"missing": [], "process_regression": True})

    def test_compare_rejects_different_verification_kinds(self):
        report = self.write("TEST-case.xml", """<testsuite name="S">
            <testcase classname="S" name="check"/>
            </testsuite>""")
        base, before = self.capture("base", "--junit", ":core:test", report)
        candidate, after = self.capture("next", "--junit", ":core:test", report, kind="composed")
        self.assertEqual(before.returncode, 0, before.stderr)
        self.assertEqual(after.returncode, 0, after.stderr)
        result = self.run_cli("compare", base, candidate)
        self.assertEqual(result.returncode, 2, result.stderr)
        self.assertIn("verification kind", result.stderr)
