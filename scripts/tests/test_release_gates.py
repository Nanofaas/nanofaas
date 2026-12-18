"""The release gate must reject failed, skipped and cancelled required jobs."""
from pathlib import Path
import json
import os
import re
import subprocess

import pytest
import yaml

ROOT = Path(__file__).resolve().parents[2]


def workflow():
    return yaml.safe_load((ROOT / '.github/workflows/gitops.yml').read_text())


def test_jvm_cluster_runs_in_parallel_and_blocks_release():
    jobs = workflow()['jobs']
    cluster = jobs['test-jvm-cluster']
    assert cluster['needs'] == jobs['test-java']['needs'] == 'plan'
    assert 'test-jvm-cluster' in jobs['release-gate']['needs']
    commands = [step.get('run', '') for step in cluster['steps']]
    build = next(i for i, cmd in enumerate(commands) if 'docker build' in cmd)
    test = next(i for i, cmd in enumerate(commands) if 'oneShotE2e -Precipe=recipes/one-shot-local-jvm.yaml' in cmd)
    assert build < test
    assert any(step.get('if') == 'always()' and 'oneShotE2e' in step.get('with', {}).get('path', '')
               for step in cluster['steps'])
    assert all('one-shot-local-jvm.yaml' not in step.get('run', '') for step in jobs['test-java']['steps'])


def test_pinned_one_shot_workload():
    jobs = workflow()["jobs"]
    revisions = set()
    for job in ("test-java", "test-jvm-cluster", "test-native-artifact"):
        steps = jobs[job]["steps"]
        checkouts = [(i, s["with"]) for i, s in enumerate(steps)
                     if s.get("with", {}).get("repository") == "Nanofaas/nanofaas-functions"]
        assert len(checkouts) == 1, f"{job} must use the external functions catalog"
        checkout, source = checkouts[0]
        assert re.fullmatch(r"[a-f0-9]{40}", source["ref"])
        revisions.add(source["ref"])
        assert source["submodules"] is True
        assert source["persist-credentials"] is False
        root = Path(source["path"])
        prepare = next(i for i, s in enumerate(steps)
                       if "scripts/prepare.py one-shot-workload/rust" in s.get("run", ""))
        assert Path(steps[prepare]["working-directory"]) == root
        host = job == "test-java"
        build = next(i for i, s in enumerate(steps) if
                     ("NANOFAAS_ONE_SHOT_WORKLOAD_BINARY=" if host else "docker build") in s.get("run", ""))
        consumer = next(i for i, s in enumerate(steps) if
                        ("./gradlew test " if host else "oneShotE2e") in s.get("run", ""))
        assert checkout < prepare < build < consumer
        assert Path(steps[build]["working-directory"]) == root / "functions/one-shot-workload/rust"
        command = steps[build]["run"]
        if host:
            assert "cargo --config .nanofaas/config.toml build --locked --offline --release" in command
            assert "GITHUB_ENV" in command
        else:
            assert "docker build -t nanofaas-one-shot-workload ." in command
        assert all("functions/rust/one-shot-workload" not in s.get("run", "") for s in steps)
    assert len(revisions) == 1


def test_required_tool_suites_are_scheduled():
    jobs = workflow()['jobs']
    commands = '\n'.join(step.get('run', '') for job in jobs.values() for step in job['steps'])
    for suite in ('scripts/tests', 'functions/test-data', 'tools/fn-init/tests'):
        assert suite in commands, f'{suite} is never run by CI'
    assert './gradlew releaseChecks -PcontrolPlaneModules=all' in commands


def test_scaffolder_prepares_rust_dependencies_before_offline_tests():
    steps = workflow()['jobs']['test-tools']['steps']
    scaffold = next(i for i, step in enumerate(steps) if step.get('name') == 'Run scaffolder tests')
    setup = next(i for i, step in enumerate(steps) if step.get('uses', '').startswith('dtolnay/rust-toolchain@'))
    fetch = next(i for i, step in enumerate(steps)
                 if 'cargo fetch --locked --manifest-path sdks/rust/Cargo.toml' in step.get('run', ''))
    assert setup < fetch < scaffold


@pytest.mark.parametrize('result', ['success', 'failure', 'cancelled', 'skipped'])
def test_aggregate_gate_rejects_unsuccessful_jobs(result):
    jobs = workflow()['jobs']
    gate = jobs['release-gate']
    assert gate['if'] == '${{ always() }}'
    assert set(gate['needs']) == set(jobs) - {'release-gate'}
    outcomes = {name: {'result': 'success'} for name in gate['needs']}
    outcomes['test-jvm-cluster']['result'] = result
    step = gate['steps'][0]
    env = dict(os.environ, JOB_RESULTS=json.dumps(outcomes), SCOPE='full')
    completed = subprocess.run(['bash', '-euo', 'pipefail', '-c', step['run']], env=env, capture_output=True)
    assert (completed.returncode == 0) == (result == 'success'), completed.stderr.decode()


def test_app_test_scope_skips_only_unrelated_jobs():
    jobs = workflow()['jobs']
    gate = jobs['release-gate']
    step = gate['steps'][0]
    assert 'needs.plan.outputs.scope' in step['env']['SCOPE']
    assert 'scope' in jobs['plan']['outputs']
    assert "needs.plan.outputs.scope" in jobs['test-java']['if']
    steps = jobs['test-java']['steps']
    assert any(':control-plane:test -PcontrolPlaneModules=all' in s.get('run', '')
               and "== 'app'" in s.get('if', '') for s in steps)
    assert not next(s for s in steps if s.get('name') == 'Run Core-Only Tests').get('if')
    expected = {}
    for name in gate['needs']:
        required = name in ('plan', 'test-java')
        expected[name] = {'result': 'success' if required else 'skipped'}
        if not required:
            assert jobs[name]['needs'] == 'plan'
            assert "needs.plan.outputs.scope" in jobs[name]['if']

    def check(results, scope='app'):
        env = dict(os.environ, JOB_RESULTS=json.dumps(results), SCOPE=scope)
        return subprocess.run(['bash', '-euo', 'pipefail', '-c', step['run']],
                              env=env, capture_output=True).returncode == 0

    assert check(expected)
    assert not check(expected, '')
    docs = {**expected, 'test-java': {'result': 'skipped'}}
    for mode in ('docs', 'reused'):
        assert check(docs, mode)
        assert not check(expected, mode)
    assert check(expected, 'module-tests')
    assert check(expected, 'queue-tests')
    for provider in ("Async", "Sync"):
        task = next(s for s in steps if s.get("name") == f"Run {provider}-Queue Concurrency Tests")
        assert "== 'queue-tests'" in task["if"]
    for job in ("test-native-artifact", "test-jvm-cluster"):
        assert "== 'modules'" in jobs[job]["if"] and "queue-tests" not in jobs[job]["if"]
    modules = {**expected, 'test-jvm-cluster': {'result': 'success'},
               'test-native-artifact': {'result': 'success'}}
    assert check(modules, 'modules')
    assert not check(expected, 'modules')
    for name in ('plan', 'test-java'):
        assert not check({k: v for k, v in expected.items() if k != name})
        for result in ('cancelled', 'failure', 'skipped'):
            assert not check({**expected, name: {'result': result}})
    assert not check({**expected, 'test-go': {'result': 'failure'}})
    assert not check({k: v for k, v in expected.items() if k != 'test-go'}, 'full')


def test_native_gate_prepares_pinned_dependencies_and_checks_http_errors():
    commands = '\n'.join(step.get('run', '') for step in workflow()['jobs']['test-native-artifact']['steps'])
    assert 'bootstrap-containerd-dependencies.sh' in commands
    assert 'assert-native-api-errors.py' in commands
    assert 'nativeControlPlaneModules' in commands and 'nativeCompile -PcontrolPlaneModules=all' not in commands
    assert 'sdks/runtime-contract' in '\n'.join(step.get('run', '') for step in workflow()['jobs']['test-tools']['steps'])


@pytest.mark.parametrize("selection,verify,release,tag,ok", [
    ("[]", "skipped", "skipped", False, True),
    ('["queues"]', "success", "skipped", False, True),
    ('["queues"]', "skipped", "skipped", False, False),
    ('["queues"]', "cancelled", "skipped", False, False),
    ('["queues"]', "failure", "skipped", False, False),
    ('["queues"]', "success", "success", True, True),
    ('["queues"]', "success", "skipped", True, False),
    ("[]", "skipped", "success", True, False),
    ("", "skipped", "skipped", False, False),
])
def test_composition_gate_requires_selected_jobs(selection, verify, release, tag, ok):
    jobs = yaml.safe_load((ROOT / ".github/workflows/selected-java-modules.yml").read_text())["jobs"]
    gate = jobs["composition-gate"]
    assert gate["if"] == "${{ always() }}"
    assert set(gate["needs"]) == set(jobs) - {"composition-gate"}
    env = dict(os.environ, PLAN="success", SELECTION=selection, VERIFY=verify,
               RELEASE=release, GITHUB_REF="refs/tags/v1" if tag else "refs/pull/42/merge")
    command = gate["steps"][0]["run"]
    result = subprocess.run(["bash", "-euo", "pipefail", "-c", command], env=env, capture_output=True)
    assert (result.returncode == 0) == ok, result.stderr.decode()


def test_core_only_gate_includes_configured_http_calibration():
    steps = workflow()['jobs']['test-java']['steps']
    core = next(step['run'] for step in steps if step.get('name') == 'Run Core-Only Tests')
    assert '*P07ConfiguredHttpCalibrationTest' in core


def test_python_sdk_gate_selects_the_installed_interpreter():
    commands = '\n'.join(step.get('run', '') for step in workflow()['jobs']['test-python']['steps'])
    assert 'uv run --python 3.12 --extra test --with-editable .' in commands


def test_async_governor_composition_is_scheduled():
    commands = '\n'.join(step.get('run', '') for step in workflow()['jobs']['test-java']['steps'])
    assert ':control-plane-modules:concurrency-control:test -PcontrolPlaneModules=async-queue,concurrency-control,forecasting,runtime-config' in commands
