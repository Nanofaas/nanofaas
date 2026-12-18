"""Sparse verifications must use the exact dependency cache prepared for this run."""
import os
from pathlib import Path
import subprocess

import pytest
import yaml

WORKFLOW = Path(__file__).resolve().parents[2] / ".github/workflows/selected-java-modules.yml"


def test_dependency_cache_is_shared_by_the_matrix():
    jobs = yaml.safe_load(WORKFLOW.read_text())["jobs"]
    plan = jobs["plan"]
    verify = jobs["verify"]
    assert verify["needs"] == "plan"
    assert "cache-primary-key" in plan["outputs"]["cache-key"]
    save = next(step for step in plan["steps"] if "actions/cache/save@" in step.get("uses", ""))
    prepare = next(step for step in plan["steps"] if "ciPrepareDependencies" in step.get("run", ""))
    assert "cache-hit" in prepare["if"] and "cache-hit" in save["if"]
    assert plan["steps"].index(prepare) < plan["steps"].index(save)
    restore = next(step for step in verify["steps"] if "actions/cache/restore@" in step.get("uses", ""))
    assert restore["with"]["key"] == "${{ needs.plan.outputs.cache-key }}"
    assert restore["with"]["fail-on-cache-miss"] is True
    assert restore["with"]["path"] == save["with"]["path"]
    assert "caches/modules-2" in restore["with"]["path"]
    assert "wrapper/dists" in restore["with"]["path"]
    assert "restore-keys" not in restore["with"]
    commands = [s["run"] for s in verify["steps"] if "verify-java-selection.py" in s.get("run", "")]
    assert len(commands) == 1 and "--offline" in commands[0]
    sdk = next(step for step in verify["steps"]
               if step.get("with", {}).get("repository") == "Nanofaas/nanofaas-sdks")
    assert sdk["with"]["path"] == ".nanofaas/sdk"
    assert sdk["with"]["ref"] == "${{ steps.sdk.outputs.revision }}"
    verify_env = next(s["env"] for s in verify["steps"] if "verify-java-selection.py" in s.get("run", ""))
    assert verify_env["ORG_GRADLE_PROJECT_nanofaasProtocolSdkDir"] == "${{ github.workspace }}/.nanofaas/sdk"
    assert verify_env["ORG_GRADLE_PROJECT_nanofaasProtocolSdkRevision"] == sdk["with"]["ref"]
    assert "nanofaasSdkCommit" in next(step["run"] for step in verify["steps"] if step.get("id") == "sdk")
    assert "warm-echo" not in prepare["run"]
    # The included SDK resolves its own compile classpaths outside the host BOM.
    for library in ("invocation-api", "logging-runtime"):
        assert f":sdk:{library}:compileJava" in prepare["run"].split()


@pytest.mark.parametrize("host,status,recover,attempts", [
    ("repo.maven.apache.org", "429", True, 2),
    ("repo.maven.apache.org", "429", False, 2),
    ("repo.maven.apache.org", "403", False, 1),
    ("example.org", "429", False, 1),
])
def test_preparation_limits_the_maven_retry(tmp_path, host, status, recover, attempts):
    steps = yaml.safe_load(WORKFLOW.read_text())["jobs"]["plan"]["steps"]
    command = next(step["run"] for step in steps if "ciPrepareDependencies" in step.get("run", ""))
    wrapper = tmp_path / "gradlew"
    wrapper.write_text("""#!/bin/bash
echo attempt >> attempts
if [[ "$RECOVER" == True && -e resolve.log && -s resolve.log ]]; then exit 0; fi
echo "    > Could not GET 'https://$HOST/maven2/example.pom'." >&2
echo "       > Received status code $STATUS from server" >&2
exit 1
""")
    wrapper.chmod(0o755)
    env = dict(os.environ, RUNNER_TEMP=str(tmp_path), HOST=host, STATUS=status, RECOVER=str(recover))
    result = subprocess.run(["bash", "-eo", "pipefail", "-c", "sleep() { :; }\n" + command],
                            cwd=tmp_path, env=env)
    assert (result.returncode == 0) == recover
    assert len((tmp_path / "attempts").read_text().splitlines()) == attempts
