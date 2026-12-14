"""The release gate must reject failed, skipped and cancelled required jobs."""
from pathlib import Path
import json
import os
import subprocess

import pytest
import yaml

ROOT = Path(__file__).resolve().parents[2]


def workflow():
    return yaml.safe_load((ROOT / '.github/workflows/gitops.yml').read_text())


def test_jvm_cluster_runs_in_parallel_and_blocks_release():
    jobs = workflow()['jobs']
    cluster = jobs['test-jvm-cluster']
    assert not cluster.get('needs')
    assert 'test-jvm-cluster' in jobs['release-gate']['needs']
    commands = [step.get('run', '') for step in cluster['steps']]
    build = next(i for i, cmd in enumerate(commands) if 'docker build' in cmd)
    test = next(i for i, cmd in enumerate(commands) if 'oneShotE2e -Precipe=recipes/one-shot-local-jvm.yaml' in cmd)
    assert build < test
    assert any(step.get('if') == 'always()' and 'oneShotE2e' in step.get('with', {}).get('path', '')
               for step in cluster['steps'])
    assert all('one-shot-local-jvm.yaml' not in step.get('run', '') for step in jobs['test-java']['steps'])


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
    outcomes[gate['needs'][0]]['result'] = result
    step = gate['steps'][0]
    env = dict(os.environ, JOB_RESULTS=json.dumps(outcomes))
    completed = subprocess.run(['bash', '-euo', 'pipefail', '-c', step['run']], env=env, capture_output=True)
    assert (completed.returncode == 0) == (result == 'success'), completed.stderr.decode()


def test_native_gate_prepares_pinned_dependencies_and_checks_http_errors():
    commands = '\n'.join(step.get('run', '') for step in workflow()['jobs']['test-native-artifact']['steps'])
    assert 'bootstrap-containerd-dependencies.sh' in commands
    assert 'assert-native-api-errors.py' in commands
    assert 'nativeControlPlaneModules' in commands and 'nativeCompile -PcontrolPlaneModules=all' not in commands
    assert 'sdks/runtime-contract' in '\n'.join(step.get('run', '') for step in workflow()['jobs']['test-tools']['steps'])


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
