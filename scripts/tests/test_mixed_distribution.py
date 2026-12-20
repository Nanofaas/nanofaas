import hashlib
import importlib.machinery
import importlib.util
import json
from pathlib import Path
import sys
from unittest.mock import MagicMock

import pytest


ROOT = Path(__file__).resolve().parents[2]
LOADER = importlib.machinery.SourceFileLoader('mixed_distribution', str(ROOT / 'scripts/test-mixed-distribution.py'))
SPEC = importlib.util.spec_from_loader(LOADER.name, LOADER)
mixed = importlib.util.module_from_spec(SPEC)
LOADER.exec_module(mixed)


@pytest.fixture
def distribution(tmp_path):
    artifact = tmp_path / 'control-plane'
    artifact.mkdir()
    binary = b'Mixed Linux executable fixture'
    (artifact / 'nanofaas-control-plane').write_bytes(binary)
    recipe = tmp_path / 'recipes/local-demo-rust.yaml'
    recipe.parent.mkdir(parents=True)
    recipe.write_text('fixture recipe', encoding='utf-8')
    identity = {
        'sourceCommit': 'b' * 40, 'profile': 'release', 'target': 'x86_64-unknown-linux-gnu',
        'binarySha256': hashlib.sha256(binary).hexdigest(),
    }
    modules = ['async-queue', 'container-deployment-provider']
    (artifact / 'artifact-manifest.json').write_text(json.dumps({
        'schemaVersion': 1, **identity, 'requestedModules': modules, 'effectiveModules': modules,
        'moduleSources': [dict(id=name, origin='official', version='1', revision='b' * 40) for name in modules],
    }), encoding='utf-8')
    components = [{
        'kind': 'control-plane', 'sdk': 'rust', 'mode': 'rust', 'artifact': 'control-plane/',
        'image': {'reference': 'nanofaas/local-demo-rust/control-plane:test', 'status': 'built', 'id': 'sha256:' + 'c' * 64},
        'source': {'revision': 'b' * 40, 'dirty': False},
        'rust': {'manifest': 'control-plane/artifact-manifest.json', **identity},
    }]
    for sdk in ['java-lite', 'python']:
        components.append({
            'kind': 'function', 'sdk': sdk, 'name': 'word-stats',
            'image': {'reference': f'nanofaas/local-demo-rust/word-stats-{sdk}:test', 'status': 'built', 'id': 'sha256:' + 'd' * 64},
        })
    path = tmp_path / 'distribution.json'
    path.write_text(json.dumps({
        'schemaVersion': 2, 'source': {'revision': 'a' * 40, 'dirty': False},
        'recipe': {'name': 'local-demo-rust', 'schemaVersion': 3, 'sha256': mixed.sha256(recipe)},
        'modules': modules, 'components': components,
    }), encoding='utf-8')
    return path


def test_refuse_v2_recipe_in_v2_report(distribution):
    document = json.loads(distribution.read_text())
    document['recipe']['schemaVersion'] = 2
    distribution.write_text(json.dumps(document))
    with pytest.raises(ValueError, match="distribution recipe"):
        mixed.load_distribution(distribution, distribution.parent / mixed.RECIPE, "a" * 40, "b" * 40)


@pytest.mark.parametrize("target", ["platform", "rust"])
@pytest.mark.parametrize("field,value", [("revision", "c" * 40), ("dirty", True)])
def test_wrong_source(distribution, target, field, value):
    document = json.loads(distribution.read_text())
    owner = document if target == "platform" else document["components"][0]
    owner["source"][field] = value
    distribution.write_text(json.dumps(document))
    with pytest.raises(ValueError, match=target):
        mixed.load_distribution(distribution, distribution.parent / mixed.RECIPE, "a" * 40, "b" * 40)


def test_manifest_from_another_binary_fails_before_docker(distribution):
    binary = distribution.parent / 'control-plane/nanofaas-control-plane'
    binary.write_bytes(b'A different executable')
    with pytest.raises(ValueError, match='binarySha256'):
        mixed.load_distribution(distribution, distribution.parent / mixed.RECIPE, 'a' * 40, 'b' * 40)


def test_manifest_digest_must_match_distribution(distribution):
    document = json.loads(distribution.read_text(encoding='utf-8'))
    document['components'][0]['rust']['binarySha256'] = 'f' * 64
    distribution.write_text(json.dumps(document), encoding='utf-8')
    with pytest.raises(ValueError, match='binarySha256'):
        mixed.load_distribution(distribution, distribution.parent / mixed.RECIPE, 'a' * 40, 'b' * 40)


def test_readonly_acceptance_is_a_failure():
    with pytest.raises(ValueError, match='read-only registration.*201'):
        mixed.check_readonly(mixed.Response(201, '{}'), mixed.Response(404, '{}'), 'before', 'before')


def test_unrelated_readonly_error_is_a_failure():
    with pytest.raises(ValueError, match='read-only catalog error'):
        mixed.check_readonly(mixed.Response(503, '{}'), mixed.Response(404, '{}'), 'before', 'before')


def test_readonly_registration_leaves_catalog_unchanged():
    refusal = mixed.Response(503, json.dumps({
        'error': 'SERVICE_UNAVAILABLE', 'message': 'Function catalog could not be written: Read-only file system',
    }))
    assert mixed.check_readonly(refusal, mixed.Response(404, '{}'), 'before', 'before') == 503
    with pytest.raises(ValueError, match='catalog changed'):
        mixed.check_readonly(refusal, mixed.Response(404, '{}'), 'before', 'after')


@pytest.mark.parametrize('case', ['default', 'override'])
def test_mixed_distribution(distribution, case):
    evidence = mixed.load_distribution(distribution, distribution.parent / mixed.RECIPE, 'a' * 40, 'b' * 40)
    settings = mixed.CASES[case]
    deployment = mixed.render_deployment(evidence, settings, 'mixed-fixture')
    assert mixed.sha256(evidence.artifact / 'nanofaas-control-plane') == evidence.binary_sha256
    assert deployment.api_port == settings.api_port
    assert deployment.readiness == ('/actuator/health/readiness', settings.management_port)
    assert deployment.liveness == ('/actuator/health/liveness', settings.management_port)
    assert deployment.env['NANOFAAS_INVOCATIONCAPACITY_INGRESSBODYBYTES'] == str(settings.limit)
    assert deployment.uid == deployment.gid == deployment.fs_group == 65532
    assert deployment.mount == '/var/lib/nanofaas'
    assert len(mixed.invocation_body(153)) == 153
    spec = json.loads(mixed.registration('blocked'))
    assert spec['executionMode'] == 'EXTERNAL'
    assert spec['endpointUrl'] == 'http://worker:8080/invoke'
    assert len(mixed.registration('blocked')) < settings.limit


def test_probe_mounts_the_shared_catalog_volume(distribution):
    evidence = mixed.load_distribution(distribution, distribution.parent / mixed.RECIPE, 'a' * 40, 'b' * 40)
    docker = MagicMock(spec=mixed.Docker)
    docker.prefix = 'mixed-fixture'
    docker.resource.return_value.__enter__.return_value = 'fixture-catalog'
    docker.container.side_effect = RuntimeError('stop before starting the probe')

    with pytest.raises(RuntimeError, match='stop before starting the probe'):
        mixed.exercise(docker, 'probe-image', evidence, mixed.CASES['default'], 'default')

    args = docker.container.call_args.args
    assert args[args.index('--mount') + 1] == 'type=volume,source=fixture-catalog,target=/catalog'


@pytest.mark.parametrize('candidate,image_matches', [(False, True), (True, True), (False, False)])
def test_platform_assembly_evidence(distribution, candidate, image_matches, monkeypatch, capsys):
    root = distribution.parent
    monkeypatch.setattr(mixed, 'ROOT', root)
    (root / 'gradle.properties').write_text('nanofaasPluginVersion=0.1.13\n')
    rust_sha = 'b' * 40
    (root / 'bom.yaml').write_text(f'sources:\n  rust:\n    rev: {rust_sha}\n')
    plugin = root / 'plugin'
    revisions = {root: 'a' * 40, plugin: 'c' * 40}
    report = json.loads(distribution.read_text())
    argv = ['test-mixed-distribution.py', '--distribution', str(distribution),
            '--assembly-only', '--docker-socket', '/tmp/unused.sock']
    if candidate:
        argv.extend(['--plugin-root', str(plugin)])
    monkeypatch.setattr(sys, 'argv', argv)
    monkeypatch.setattr(sys, 'platform', 'linux')
    monkeypatch.setattr(mixed, 'git_revision', revisions.__getitem__)
    docker = MagicMock(spec=mixed.Docker)
    expected_images = {item['image']['reference']: item['image']['id'] for item in report['components']}
    expected_binary = (root / 'control-plane/nanofaas-control-plane').read_bytes()

    def docker_call(command, *args):
        if command == 'image':
            return expected_images[args[-1]]
        if command == 'create':
            assert args == ('--pull=never', '--network', 'none', report['components'][0]['image']['id'])
            return 'image-container'
        if command == 'cp':
            assert args[0] == 'image-container:/bin/nanofaas'
            Path(args[1]).write_bytes(expected_binary if image_matches else b'Wrong image executable')
            return ''
        assert command == 'rm' and args == ('image-container',)
        return ''

    docker.call.side_effect = docker_call
    monkeypatch.setattr(mixed, 'Docker', lambda socket: docker)

    if not image_matches:
        with pytest.raises(SystemExit) as error:
            mixed.main()
        assert error.value.code == 1
        out = capsys.readouterr()
        assert 'image executable digest does not match' in out.err
        assert not out.out
        docker.call.assert_called_with('rm', 'image-container')
        return

    mixed.main()

    evidence = json.loads(capsys.readouterr().out)
    assert evidence['platformRevision'] == revisions[root]
    assert evidence['rustRevision'] == rust_sha
    assert evidence['plugin'] == ({'checkoutRevision': revisions[plugin]} if candidate
                                  else {'publishedVersion': '0.1.13'})
    assert evidence['recipe'] == report['recipe']
    assert evidence['images'] == expected_images
    assert evidence['imageBinarySha256'] == report['components'][0]['rust']['binarySha256']
    assert 'docker' not in evidence
    assert docker.call.call_count == len(expected_images) + 3
