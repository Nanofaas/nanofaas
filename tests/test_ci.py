from pathlib import Path
import unittest

import yaml


ROOT = Path(__file__).resolve().parents[1]
WORKFLOW = ROOT / ".github/workflows/mixed-distribution.yml"


class PlatformWorkflowTest(unittest.TestCase):
    def test_locked_dependencies_are_fetched_before_offline_rust_checks(self):
        steps = yaml.safe_load(WORKFLOW.read_text())["jobs"]["verify"]["steps"]
        commands = [line.strip() for step in steps if step.get("working-directory") == "rust"
                    for line in step.get("run", "").splitlines()]
        first_build = next(i for i, line in enumerate(commands) if "xtask -- build --verify" in line)
        self.assertIn("cargo fetch --locked", commands[:first_build])
        self.assertIn("cargo fetch --locked --manifest-path tools/architecture/Cargo.toml",
                      commands[:first_build])

    def test_read_only(self):
        workflow = yaml.safe_load(WORKFLOW.read_text())
        self.assertEqual(workflow["permissions"], {"contents": "read"})
        self.assertIn("pull_request", workflow[True])  # YAML 1.1 reads "on" as true
        for word in ("nanolab", "docker push", "publishRecipe", "pull_request_target"):
            self.assertNotIn(word, WORKFLOW.read_text().lower())
        for step in workflow["jobs"]["verify"]["steps"]:
            if "uses" in step:
                self.assertRegex(step["uses"], "@[0-9a-f]{40}$")

    def test_verification(self):
        workflow = WORKFLOW.read_text()
        for case in ["run_dispatcher.py", "run_rust_sdk.py ../rust ../sdks", "run_profiles.py --previous-bom", "github.event.pull_request.base.sha",
                     "tests/assembly.py", "smoke_compose.py", "test-mixed-distribution.py", "helm lint"]:
            self.assertIn(case, workflow)
        self.assertNotIn("--rust-root", workflow)
        self.assertNotIn("continue-on-error", workflow)
        self.assertIn("if: always()", workflow)

    def test_checkout_pins(self):
        text = WORKFLOW.read_text()
        for role in ("java", "rust", "sdks"):
            self.assertIn("ref: ${{ steps.pins.outputs." + role + " }}", text)
        self.assertNotIn("ref: main", text)

    def test_recipe_builds_use_the_external_sdk_at_the_bom_revision(self):
        steps = yaml.safe_load(WORKFLOW.read_text())["jobs"]["verify"]["steps"]
        sdk = next(step["with"] for step in steps
                   if step.get("with", {}).get("repository") == "Nanofaas/nanofaas-sdks")
        assembly = next(step for step in steps if "assembleRecipe" in step.get("run", ""))
        env = assembly.get("env", {})
        self.assertEqual(env.get("ORG_GRADLE_PROJECT_nanofaasProtocolSdkDir"),
                         "${{ github.workspace }}/" + sdk["path"])
        self.assertEqual(env.get("ORG_GRADLE_PROJECT_nanofaasProtocolSdkRevision"),
                         sdk["ref"])

    def test_published_plugin(self):
        workflow = WORKFLOW.read_text()
        for override in ("nanofaas-gradle-plugin", "nanofaasPluginDir", "nanofaasGradlePluginDir",
                         "--plugin", "NANOFAAS_PLUGIN_DIR"):
            with self.subTest(override=override):
                self.assertNotIn(override, workflow)
