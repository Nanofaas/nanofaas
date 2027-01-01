from pathlib import Path
import unittest

import yaml


ROOT = Path(__file__).resolve().parents[1]
WORKFLOW = ROOT / ".github/workflows/mixed-distribution.yml"


class PlatformWorkflowTest(unittest.TestCase):
    def test_parallel_workers_cover_each_distribution_once(self):
        verify = yaml.safe_load(WORKFLOW.read_text())["jobs"]["verify"]
        rows = verify["strategy"]["matrix"]["include"]
        profiles = yaml.safe_load((ROOT / "bom.yaml").read_text())["profiles"]
        expected = [{"suite": "deployment"}, {"suite": "demos"}]
        expected.extend({"suite": "profiles", "profile": name} for name in profiles)
        self.assertCountEqual(rows, expected)
        self.assertFalse(verify["strategy"]["fail-fast"])
        steps = verify["steps"]
        for command, suite in (("helm_java.py", "deployment"), ("helm lint", "deployment"), ("run_dispatcher.py", "deployment"),
                               ("smoke_compose.py", "demos"), ("test-mixed-distribution.py", "demos"),
                               ("run_profiles.py", "profiles")):
            matches = [s.get("if") for s in steps if command in s.get("run", "")]
            self.assertEqual(matches, [f"matrix.suite == '{suite}'"])
        assembly, = [s for s in steps if "assembleRecipe" in s.get("run", "")]
        self.assertEqual(assembly["if"], "matrix.suite != 'deployment'")
        self.assertIn('tests/assembly.py -k', assembly["run"])
        self.assertIn('filter="local-demo or test_rust_recipe_image_arguments"', assembly["run"])
        upload, = [s for s in steps if "upload-artifact" in s.get("uses", "")]
        self.assertIn("matrix.profile", upload["with"]["name"])
        self.assertIn('["profiles"][os.environ["PROFILE"]]', assembly["run"])
        comparison, = [s for s in steps if "run_profiles.py" in s.get("run", "")]
        for step in (assembly, comparison):
            self.assertEqual(step["env"]["PROFILE"], "${{ matrix.profile }}")
        self.assertIn('--profile "$PROFILE"', comparison["run"])
        self.assertIn("matrix.suite", upload["with"]["name"])

    def test_rust_helm_requirement_is_scoped_to_the_test_step(self):
        workflow = yaml.safe_load(WORKFLOW.read_text())
        verify = workflow["jobs"]["verify"]
        flag = "NANOFAAS_REQUIRE_RUST_HELM_ARTIFACTS"
        self.assertNotIn(flag, workflow.get("env", {}))
        self.assertNotIn(flag, verify.get("env", {}))
        guarded = [step for step in verify["steps"] if flag in step.get("env", {})]
        self.assertEqual(len(guarded), 1)
        self.assertEqual(guarded[0]["env"][flag], "1")
        self.assertIn("scripts/tests", guarded[0]["run"])

    def test_release_qualification_is_separate_and_requires_all_workers(self):
        text = WORKFLOW.with_name("release-qualification.yml").read_text()
        workflow = yaml.safe_load(text)
        self.assertNotIn("pull_request", workflow[True])
        self.assertEqual(workflow[True]["push"], {"tags": ["v*"]})
        self.assertNotIn("publishRecipe", text)
        self.assertNotIn("docker push", text)
        self.assertNotIn("migration-sample", text)
        self.assertNotIn("continue-on-error", text)
        worker = workflow["jobs"]["assemble"]
        matrix = worker["strategy"]["matrix"]
        self.assertEqual(set(matrix["profile"]), {"default", "jvm", "native", "rust"})
        self.assertEqual({row["arch"]: row["runner"] for row in matrix["target"]},
                         {"amd64": "ubuntu-24.04", "arm64": "ubuntu-24.04-arm"})
        self.assertEqual(worker["runs-on"], "${{ matrix.target.runner }}")
        self.assertLess(text.index("assembleRecipe"), text.index("scripts/check_release.py"))
        self.assertLess(text.index("scripts/check_release.py"), text.index("upload-artifact@"))
        selection, export, upload = worker["steps"][-3:]
        self.assertIn("export_refs", selection["run"])
        self.assertEqual(export["if"], "steps.selection.outputs.export == 'true'")
        self.assertEqual(selection["if"], "(github.ref_type == 'tag' || inputs.release_tag != '') && vars.RELEASE_IMAGE_RECIPIENT != ''")
        self.assertIn('export GNUPGHOME="$RUNNER_TEMP/gnupg"', export["run"])
        self.assertLess(export["run"].index('mkdir -m 700 "$GNUPGHOME"'), export["run"].index("gpg --batch"))
        self.assertIn("--encrypt", export["run"])
        self.assertTrue(upload["with"]["path"].endswith(".tar.gz.gpg"))
        self.assertEqual(upload["if"], export["if"])
        self.assertIn("docker image save", export["run"])
        self.assertIn("encrypt files", export["run"])
        self.assertIn("encrypt images", export["run"])
        self.assertTrue(upload["with"]["name"].startswith("images-"))
        self.assertIn("Release tag differs", text)
        gate = workflow["jobs"]["qualify"]
        source = worker["steps"][0]["with"]["ref"]
        self.assertIn("refs/tags/{0}", source)
        self.assertEqual(gate["steps"][1]["with"]["ref"], source)
        self.assertIn("$(git rev-parse HEAD)", gate["steps"][-1]["run"])
        self.assertEqual(gate["needs"], "assemble")
        self.assertIn("needs.assemble.result", text)
        self.assertIn("scripts/check_release_matrix.py", text)

    def test_locked_dependencies_are_fetched_before_offline_rust_checks(self):
        steps = yaml.safe_load(WORKFLOW.read_text())["jobs"]["verify"]["steps"]
        commands = [line.strip() for step in steps if step.get("working-directory") == "rust"
                    for line in step.get("run", "").splitlines()]
        first_build = next(i for i, line in enumerate(commands) if "xtask -- build --verify" in line)
        self.assertIn("cargo fetch --locked", commands[:first_build])
        self.assertIn("cargo fetch --locked --manifest-path tools/architecture/Cargo.toml",
                      commands[:first_build])

    def test_plugin_matrix_assembles_the_platform_demo(self):
        compatibility = ROOT / ".github/workflows/plugin-compatibility.yml"
        job = yaml.safe_load(compatibility.read_text())["jobs"]["assemble"]
        self.assertEqual(job["strategy"]["matrix"]["plugin"], ["published", "candidate"])
        steps = job["steps"]
        assembly = next(i for i, step in enumerate(steps) if "assembleRecipe" in step.get("run", ""))
        self.assertEqual(steps[assembly]["working-directory"], "platform")
        for recipe in ("core-java", "core-rust", "local-demo", "local-demo-rust"):
            self.assertIn(recipe, steps[assembly]["run"].split())
        self.assertIn("tests/assembly.py -k test_reports", steps[assembly]["run"])
        self.assertIn("scripts/smoke_compose.py", steps[assembly]["run"])
        self.assertIn("scripts/helm_values.py", steps[assembly]["run"])
        self.assertIn("-PnanofaasPluginDir=", steps[assembly]["run"])
        self.assertIn("--plugin-root", steps[assembly]["run"])
        probe, = (s for s in steps[assembly+1:] if "test_rust_recipe_image_arguments" in s.get("run", ""))
        self.assertEqual(probe["if"], "matrix.plugin == 'candidate'")
        self.assertEqual(probe["working-directory"], "platform")
        commands = [line.strip() for step in steps[:assembly]
                    if step.get("working-directory") == "rust" and "if" not in step
                    for line in step.get("run", "").splitlines()]
        self.assertIn("cargo fetch --locked", commands)
        self.assertIn("cargo fetch --locked --manifest-path tools/architecture/Cargo.toml", commands)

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

    def test_module_parity_checks_the_bom_checkouts_before_building(self):
        steps = yaml.safe_load(WORKFLOW.read_text())["jobs"]["verify"]["steps"]
        parity = next(i for i, step in enumerate(steps) if "compare_modules.py" in step.get("run", ""))
        for role in ("java", "rust"):
            checkout = next(i for i, step in enumerate(steps) if step.get("with", {}).get("path") == role)
            self.assertLess(checkout, parity)
        self.assertIn("--bom bom.yaml --java ../java --rust ../rust", steps[parity]["run"])
        first_build = next(i for i, step in enumerate(steps) if "xtask -- build" in step.get("run", ""))
        self.assertLess(parity, first_build)

    def test_one_gradle_cache_writer_before_matrix(self):
        jobs = yaml.safe_load(WORKFLOW.read_text())["jobs"]
        plan = jobs["plan"]
        workers = jobs["verify"]["steps"]
        restore, = [s for s in plan["steps"] if "actions/cache/restore@" in s.get("uses", "")]
        save, = [s for s in plan["steps"] if "actions/cache/save@" in s.get("uses", "")]
        prepare, = [s for s in plan["steps"] if "ciPrepareDependencies" in s.get("run", "")]
        self.assertIn("steps.scope.outputs.scope", restore["if"])
        self.assertIn("bom.yaml", restore["with"]["key"])
        self.assertIn("gradle.properties", restore["with"]["key"])
        # "all" selects Kubernetes, which excludes the Docker provider in managed.
        for command in ("--no-daemon help", "-PcontrolPlaneModules=all",
                        "-PcontrolPlaneModules=container-deployment-provider", "-p ../sdks"):
            self.assertIn(command, prepare["run"])
        self.assertIn("cache-hit", prepare["if"])
        self.assertEqual(prepare["if"], save["if"])
        self.assertLess(plan["steps"].index(prepare), plan["steps"].index(save))
        self.assertIn("cache-primary-key", save["with"]["key"])
        self.assertEqual(plan["outputs"]["gradle-key"], save["with"]["key"])
        read, = [s for s in workers if "actions/cache/" in s.get("uses", "")]
        self.assertIn("actions/cache/restore@", read["uses"])
        self.assertEqual(read["with"]["key"], "${{ needs.plan.outputs.gradle-key }}")
        self.assertTrue(read["with"]["fail-on-cache-miss"])
        for step in (restore, save, read):
            self.assertEqual(step["with"]["path"], restore["with"]["path"])
        self.assertFalse(any(s.get("with", {}).get("cache") == "gradle" for s in workers))

    def test_preparation_retries_only_throttling_once(self):
        import os
        import subprocess
        import tempfile

        steps = yaml.safe_load(WORKFLOW.read_text())["jobs"]["plan"]["steps"]
        command, = [s["run"] for s in steps if "ciPrepareDependencies" in s.get("run", "")]
        with tempfile.TemporaryDirectory() as work:
            root = Path(work)
            wrapper = root / "gradlew"
            wrapper.write_text('#!/bin/sh\necho attempt >> attempts\necho "$FAILURE"\nexit 1\n')
            wrapper.chmod(0o755)
            for failure, attempts in [("Received status code 429", 2), ("Compilation failed", 1)]:
                with self.subTest(failure=failure):
                    log = root / "attempts"
                    log.write_text("")
                    result = subprocess.run(["bash", "-c", "sleep() { :; }\n" + command],
                                            cwd=work, capture_output=True,
                                            env=dict(os.environ, RUNNER_TEMP=work, FAILURE=failure))
                    self.assertNotEqual(result.returncode, 0)
                    self.assertEqual(len(log.read_text().splitlines()), attempts)

    def test_checkout_pins(self):
        text = WORKFLOW.read_text()
        for role in ("java", "rust", "sdks"):
            self.assertIn("ref: ${{ needs.plan.outputs." + role + " }}", text)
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


class RequiredWorkflowTest(unittest.TestCase):
    def test_scoped_bom_gate(self):
        import os
        import subprocess
        jobs = yaml.safe_load(WORKFLOW.read_text())["jobs"]
        self.assertIn("Nanofaas/.github/actions/ci-scope@", str(jobs["plan"]))
        self.assertEqual(jobs["verify"]["needs"], "plan")
        self.assertEqual(set(jobs["required"]["needs"]), {"plan", "verify"})
        command = jobs["required"]["steps"][0]["run"]
        for scope in ("run", "full", "docs", "reused", ""):
            for outcome in ("cancelled", "skipped", "failure", "success", ""):
                expected = outcome == ("skipped" if scope in ("docs", "reused") else "success")
                for plan in ("success", "failure"):
                    env = dict(os.environ, SCOPE=scope, VERIFY=outcome, PLAN=plan)
                    result = subprocess.run(["bash", "-e", "-c", command], env=env, capture_output=True)
                    self.assertEqual(result.returncode == 0, bool(scope) and expected and plan == "success")
