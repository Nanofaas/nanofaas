#!/usr/bin/env python3
"""Verify Gradle mixed distributions on Linux and exercise the platform build with Helm inputs."""

import argparse
from contextlib import contextmanager
from dataclasses import dataclass
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import subprocess
import sys
import tempfile
import time
import uuid

import yaml


ROOT = Path(__file__).resolve().parents[1]
CHART = ROOT / 'deploy/helm/nanofaas'
RECIPE = Path('recipes/local-demo-rust.yaml')
LEGACY_RECIPE = Path('recipes/gradle/local-demo-rust.yaml')
CATALOG = 'NANOFAAS_REGISTRY_PATH'
INGRESS = 'NANOFAAS_INVOCATIONCAPACITY_INGRESSBODYBYTES'
FUNCTIONS = '/v1/functions'
ECHO = f'{FUNCTIONS}/echo'
INVOKE = f'{ECHO}:invoke'
# The probe container is also an independent EXTERNAL backend on the isolated network.
HTTP_ECHO = """
import json
from http.server import BaseHTTPRequestHandler, HTTPServer

class Echo(BaseHTTPRequestHandler):
    def do_POST(self):
        request = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
        body = json.dumps(request['input']).encode()
        self.send_response(200)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(body)))
        self.end_headers()
        self.wfile.write(body)

HTTPServer(('0.0.0.0', 8080), Echo).serve_forever()
"""

HTTP_CLIENT = '''
import json, sys, urllib.error, urllib.request
method, url = sys.argv[1:]
body = sys.stdin.buffer.read()
request = urllib.request.Request(url, data=body or None, method=method,
                                 headers={'Content-Type': 'application/json'})
client = urllib.request.build_opener(urllib.request.ProxyHandler({}))
try:
    response = client.open(request, timeout=2)
except urllib.error.HTTPError as error:
    response = error
except (urllib.error.URLError, TimeoutError):
    print('[0, ""]')
    sys.exit()
with response:
    print(json.dumps([response.status, response.read().decode('utf-8')]))
'''


@dataclass(frozen=True)
class Distribution:
    artifact: Path
    binary_sha256: str
    images: dict[str, str]
    image: str
    rust: dict
    recipe: dict
    modules: list[str]


@dataclass(frozen=True)
class Case:
    api_port: int
    management_port: int
    limit: int


CASES = {'default': Case(8080, 8081, 1048576), 'override': Case(18080, 18081, 128)}


@dataclass(frozen=True)
class Deployment:
    image: str
    args: list[str]
    env: dict[str, str]
    uid: int
    gid: int
    fs_group: int
    mount: str
    api_port: int
    readiness: tuple[str, int]
    liveness: tuple[str, int]


@dataclass(frozen=True)
class Response:
    status: int
    body: str

    def json(self):
        return json.loads(self.body)


def require(condition, message):
    if not condition:
        raise ValueError(message)


def sha256(path):
    with path.open('rb') as handle:
        return hashlib.file_digest(handle, 'sha256').hexdigest()


def read_json(path):
    return json.loads(path.read_text(encoding='utf-8'))


def checked_sha(value, label, pattern=r'[0-9a-f]{40}'):
    require(isinstance(value, str) and re.fullmatch(pattern, value), f'invalid {label}')
    return value


def run(command, *, input_text=None, env=None, allow_failure=False):
    result = subprocess.run(command, input=input_text, env=env, capture_output=True, text=True, timeout=30)
    if result.returncode and not allow_failure:
        raise RuntimeError(f'{command[0]} {command[1]} exited {result.returncode}: {result.stderr.strip()}')
    return result


def git_revision(root):
    return checked_sha(run(['git', '-C', str(root), 'rev-parse', 'HEAD']).stdout.strip(), 'Git revision')


def load_distribution(path, recipe_path, source_sha, rust_sha, *, source_name='platform'):
    report = read_json(path)
    require(report['schemaVersion'] == 2, 'expected a Gradle distribution with schemaVersion 2')
    recipe = report['recipe']
    require(recipe['name'] == recipe_path.stem and recipe['schemaVersion'] == 2
            and recipe['sha256'] == sha256(recipe_path), 'distribution recipe does not match the input file')
    require(report['source']['revision'] == source_sha and report['source']['dirty'] is False,
            f'distribution must match the clean {source_name} checkout')
    components = report['components']
    required_components = [('control-plane', 'rust'), ('function', 'java-lite'), ('function', 'python')]
    require(sorted((item['kind'], item['sdk']) for item in components) == required_components,
            'expected a Rust control plane and Java Lite and Python function images')
    plane = next(item for item in components if item['kind'] == 'control-plane')
    require(plane['source']['revision'] == rust_sha and plane['source']['dirty'] is False,
            'control-plane source must match the clean rust revision')
    require(plane['mode'] == 'rust' and plane['artifact'] == 'control-plane/'
            and plane['rust']['manifest'] == 'control-plane/artifact-manifest.json', 'invalid Rust artifact paths')
    artifact = path.parent / 'control-plane'
    manifest_path = artifact / 'artifact-manifest.json'
    binary = artifact / 'nanofaas-control-plane'
    require(all(item.resolve().is_relative_to(path.parent.resolve()) for item in (manifest_path, binary)),
            'Rust artifact escapes the distribution directory')
    manifest = read_json(manifest_path)
    require(manifest['sourceCommit'] == rust_sha, 'artifact Rust revision does not match the expected revision')
    for key in ('sourceCommit', 'profile', 'target', 'binarySha256'):
        require(plane['rust'][key] == manifest[key], f'distribution {key} does not match the Rust manifest')
    digest = checked_sha(manifest['binarySha256'], 'binarySha256', r'[0-9a-f]{64}')
    require(sha256(binary) == digest, 'binarySha256 does not match the staged executable')
    modules = manifest['effectiveModules']
    require(sorted(modules) == sorted(report['modules']) == ['async-queue', 'container-deployment-provider'],
            'unexpected mixed control-plane modules')
    images = {}
    for item in components:
        image = item['image']
        reference = image['reference']
        require(image['status'] == 'built' and re.fullmatch(r'[a-z0-9]+(?:[._/-][a-z0-9]+)*:[\w][\w.-]{0,127}', reference, re.ASCII),
                f'expected a tagged locally built image for {item["sdk"]}')
        images[reference] = checked_sha(image['id'], 'local image ID', r'sha256:[0-9a-f]{64}')
    require(len(images) == len(components), 'distribution reuses an image reference across components')
    return Distribution(artifact, digest, images, plane['image']['reference'], plane['rust'], recipe, modules)


def render_deployment(distribution, case, network):
    repository, tag = distribution.image.rsplit(':', 1)
    generated = run([sys.executable, str(ROOT / 'scripts/rust-helm-values.py'), str(distribution.artifact),
                     '--repository', repository, '--tag', tag]).stdout
    values = json.loads(generated)
    control_plane = values['controlPlane']
    control_plane['extraEnv'] = [
        {'name': 'DOCKER_HOST', 'value': 'unix:///daemon.sock'},
        {'name': 'NANOFAAS_CONTAINERLOCAL_RUNTIMEADAPTER', 'value': 'docker-java'},
        {'name': 'NANOFAAS_CONTAINERLOCAL_NETWORKNAME', 'value': network},
        {'name': 'NANOFAAS_CONTAINERLOCAL_NAMESPACE', 'value': network},
    ]
    if case == CASES['override']:
        control_plane.update(service={'ports': {'http': case.api_port, 'actuator': case.management_port}},
                             invocationCapacity={'ingressBodyBytes': case.limit},
                             scheduler={'strategy': 'per-function'})
    with tempfile.TemporaryDirectory(prefix='nanofaas-helm-') as directory:
        path = Path(directory) / 'values.json'
        path.write_text(json.dumps(values), encoding='utf-8')
        rendered = run(['helm', 'template', 'mixed', str(CHART), '--namespace', network,
                        '--show-only', 'templates/control-plane-deployment.yaml', '-f', str(path)]).stdout
    document = yaml.safe_load(rendered)
    spec = document['spec']
    require(spec['replicas'] == 1 and spec['strategy']['type'] == 'Recreate', 'unexpected Deployment rollout')
    pod = spec['template']['spec']
    container, = pod['containers']
    mount, = container['volumeMounts']
    volume, = pod['volumes']
    require(volume['name'] == mount['name'] and 'persistentVolumeClaim' in volume,
            'expected a persistent registry volume')
    security = pod['securityContext']
    require({security['runAsUser'], security['runAsGroup'], security['fsGroup']} == {65532},
            'expected chart UID, GID and fsGroup 65532')
    env = {}
    for item in container['env']:
        if 'valueFrom' in item:
            require(item['valueFrom'] == {'fieldRef': {'fieldPath': 'metadata.namespace'}},
                    f'unsupported rendered environment source for {item["name"]}')
            env[item['name']] = document['metadata']['namespace']
        else:
            env[item['name']] = item['value']
    require(PurePosixPath(env[CATALOG]).parent == PurePosixPath(mount['mountPath']),
            'the rendered catalog must reside in the rendered registry mount')
    require(int(env[INGRESS]) == case.limit, 'rendered ingress limit differs from the case')
    require(container['image'] == distribution.image and 'command' not in container, 'unexpected rendered image or entrypoint override')
    api, management = [item['containerPort'] for item in container['ports']]
    require((api, management) == (case.api_port, case.management_port), 'rendered ports differ from the case')
    probes = []
    for name in ('readiness', 'liveness'):
        probe = container[f'{name}Probe']['httpGet']
        require(probe == {'path': f'/actuator/health/{name}', 'port': management}, f'unexpected {name} probe')
        probes.append((probe['path'], probe['port']))
    return Deployment(container['image'], container['args'], env, security['runAsUser'], security['runAsGroup'],
                      security['fsGroup'], mount['mountPath'], api, *probes)


class Docker:
    def __init__(self, socket):
        self.socket = socket.resolve()
        require(self.socket.is_socket() and ',' not in str(self.socket), 'expected a local Docker Unix socket')
        self.group = self.socket.stat().st_gid
        self.prefix = f'nanofaas-mixed-{uuid.uuid4().hex[:12]}'
        self.command = ['docker', '--host', f'unix://{self.socket}']
        self.env = os.environ.copy()
        self.env.pop('DOCKER_CONTEXT', None)

    def call(self, *args, **kwargs):
        return run([*self.command, *args], env=self.env, **kwargs).stdout.strip()

    @contextmanager
    def resource(self, kind, name, *options):
        resource = self.call(kind, 'create', *options, name)
        try:
            yield resource
        finally:
            self.call(kind, 'rm', resource)

    @contextmanager
    def container(self, name, *args):
        container = self.call('create', '--pull=never', '--name', name, *args)
        try:
            self.call('start', container)
            yield container
        except Exception:
            logs = run([*self.command, 'logs', container], env=self.env, allow_failure=True)
            sys.stderr.write(logs.stdout + logs.stderr)
            raise
        finally:
            self.call('rm', '--force', container)

    def request(self, client, host, port, path, method='GET', body=None):
        result = self.call('exec', '-i', client, 'python', '-c', HTTP_CLIENT,
                           method, f'http://{host}:{port}{path}', input_text=body or '')
        return Response(*json.loads(result))

    @contextmanager
    def plane(self, name, network, volume, deployment, image_id, *, readonly=False):
        mount = f'type=volume,source={volume},target={deployment.mount}'
        if readonly:
            mount += ',readonly'
        env = [part for key, value in deployment.env.items() for part in ('--env', f'{key}={value}')]
        with self.container(name, '--network', network, '--user', f'{deployment.uid}:{deployment.gid}',
                            '--group-add', str(self.group), '--read-only', '--mount', mount,
                            '--mount', f'type=bind,source={self.socket},target=/daemon.sock,readonly',
                            *env, image_id, *deployment.args) as container:
            state = json.loads(self.call('inspect', container))[0]
            require(state['Image'] == image_id and state['Path'] == '/bin/nanofaas'
                    and state['Args'] == deployment.args, 'container did not launch the pinned image and rendered arguments')
            catalog_mount = next(item for item in state['Mounts'] if item['Destination'] == deployment.mount)
            require(catalog_mount['Name'] == volume and catalog_mount['RW'] is not readonly,
                    'catalog mount differs from the requested volume or access mode')
            yield container


def expect_status(response, expected, label):
    require(response.status == expected, f'{label} expected HTTP {expected}, got {response.status}: {response.body[:500]}')
    return response.status


def wait_for_probes(docker, client, host, container, deployment):
    deadline = time.monotonic() + 30
    while True:
        probes = {key: docker.request(client, host, port, path) for key, (path, port) in
                  (('readiness', deployment.readiness), ('liveness', deployment.liveness))}
        if all(response.status == 200 and response.json() == {'status': 'UP'} for response in probes.values()):
            return {key: value.status for key, value in probes.items()}
        running = docker.call('inspect', '--format', '{{.State.Running}}', container)
        require(running == 'true' and time.monotonic() < deadline,
                f'control plane did not pass health probes: {probes}')
        time.sleep(0.25)


def invocation_body(size):
    return '{"input":"' + 'x' * (size - 12) + '"}'


def registration(name):
    return json.dumps({'name': name, 'image': 'unused', 'executionMode': 'EXTERNAL',
                       'endpointUrl': 'http://worker:8080/invoke'}, separators=(',', ':'))


def check_readonly(refused, blocked, before, after):
    expect_status(refused, 503, 'read-only registration')
    error = refused.json()
    require(error.get('error') == 'SERVICE_UNAVAILABLE'
            and error.get('message', '').startswith('Function catalog could not be written: '),
            f'unexpected read-only catalog error: {error}')
    expect_status(blocked, 404, 'lookup of rejected function')
    require(before == after, 'catalog changed following the read-only registration')
    return refused.status


def check_invocation(response, value):
    expect_status(response, 200, 'EXTERNAL invocation')
    result = response.json()
    require(result['status'] == 'success' and result['output'] == value, 'EXTERNAL invocation did not echo the input')


def container_binary_sha256(docker, container):
    with tempfile.TemporaryDirectory(prefix='nanofaas-binary-') as directory:
        binary = Path(directory) / 'nanofaas'
        docker.call('cp', f'{container}:/bin/nanofaas', str(binary))
        return sha256(binary)


def exercise(docker, client_image, distribution, case, case_name):
    network = f'{docker.prefix}-{case_name}'
    deployment = render_deployment(distribution, case, network)
    image_id = distribution.images[deployment.image]
    plane_name = f'{network}-plane'
    catalog = '/catalog/' + PurePosixPath(deployment.env[CATALOG]).name
    with (docker.resource('network', network, '--internal'),
          docker.resource('volume', f'{network}-catalog') as volume,
          docker.container(f'{network}-probe', '--network', network,
                           '--mount', f'type=volume,source={volume},target=/catalog',
                           '--network-alias', 'worker', client_image, 'python', '-c', HTTP_ECHO) as client):
        docker.call('exec', client, 'python', '-c', 'import os,sys; os.chown("/catalog", int(sys.argv[1]), int(sys.argv[2]))',
                    str(deployment.uid), str(deployment.fs_group))

        def request(path, method='GET', body=None):
            return docker.request(client, plane_name, deployment.api_port, path, method, body)

        def catalog_hash():
            return docker.call('exec', client, 'python', '-c',
                               'import hashlib,sys; print(hashlib.sha256(open(sys.argv[1], "rb").read()).hexdigest())', catalog)

        with docker.plane(plane_name, network, volume, deployment, image_id) as plane:
            probes = wait_for_probes(docker, client, plane_name, plane, deployment)
            digest = container_binary_sha256(docker, plane)
            require(digest == distribution.binary_sha256, 'running executable digest does not match the artifact manifest')
            expect_status(request(FUNCTIONS, 'POST', registration('echo')), 201, 'EXTERNAL registration')
            before = request(ECHO)
            expect_status(before, 200, 'function before restart')
            check_invocation(request(INVOKE, 'POST', '{"input":"echo"}'), 'echo')
            boundary = request(INVOKE, 'POST', invocation_body(153))
            if case.limit >= 153:
                check_invocation(boundary, 'x' * 141)
            else:
                expect_status(boundary, 413, '153-byte body')
            oversized = max(153, case.limit + 1)
            rejection = boundary if oversized == 153 else request(INVOKE, 'POST', invocation_body(oversized))
            expect_status(rejection, 413, f'{oversized}-byte body')
            saved = catalog_hash()
            docker.call('stop', '--time', '5', plane)

        with docker.plane(plane_name, network, volume, deployment, image_id) as plane:
            restarted_probes = wait_for_probes(docker, client, plane_name, plane, deployment)
            after = request(ECHO)
            expect_status(after, 200, 'function after restart')
            require(before.json() == after.json() and saved == catalog_hash(), 'function catalog changed after restart')
            check_invocation(request(INVOKE, 'POST', '{"input":"echo"}'), 'echo')
            docker.call('stop', '--time', '5', plane)

        with docker.plane(plane_name, network, volume, deployment, image_id, readonly=True) as plane:
            readonly_probes = wait_for_probes(docker, client, plane_name, plane, deployment)
            refusal = request(FUNCTIONS, 'POST', registration('blocked'))
            readonly_status = check_readonly(refusal, request(f'{FUNCTIONS}/blocked'), saved, catalog_hash())
            kept = request(ECHO)
            expect_status(kept, 200, 'existing function on read-only volume')
            require(kept.json() == before.json(), 'previous function changed on the read-only mount')
            docker.call('stop', '--time', '5', plane)

    return {'ports': {'api': case.api_port, 'management': case.management_port}, 'uid': deployment.uid,
            'gid': deployment.gid, 'runningBinarySha256': digest, 'probes': probes, 'restartProbes': restarted_probes,
            'ingressBodyBytes': case.limit, 'body153Status': boundary.status, 'oversizedBodyBytes': oversized,
            'oversizedBodyStatus': rejection.status, 'catalogSha256': saved, 'functionSurvivedRestart': True,
            'readOnlyProbes': readonly_probes, 'readOnlyRegistrationStatus': readonly_status,
            'readOnlyCatalogUnchanged': True}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--distribution', required=True, type=Path)
    parser.add_argument('--plugin-root', type=Path, help='checkout used for the candidate assembly')
    parser.add_argument('--legacy-java-root', type=Path, help='verify the assembly and local image IDs of a Java-root build')
    parser.add_argument('--rust-root', type=Path, help='explicit Rust checkout used by the legacy Java-root build')
    parser.add_argument('--docker-socket', type=Path, default=os.environ.get('TEST_DOCKER_SOCKET'))
    parser.add_argument('--probe-image', default='python:3.12-alpine', help='locally available Python 3.12+ image')
    args = parser.parse_args()
    if sys.platform != 'linux' or args.docker_socket is None:
        parser.error('this check requires Linux and a dedicated local daemon via TEST_DOCKER_SOCKET or --docker-socket')
    if bool(args.legacy_java_root) != bool(args.rust_root):
        parser.error('--legacy-java-root and --rust-root must be used together')
    try:
        if args.legacy_java_root:
            source_root = args.legacy_java_root
            source_name = 'java'
            rust_sha = git_revision(args.rust_root)
            recipe_path = args.rust_root / LEGACY_RECIPE
            version_key = 'nanofaasGradlePluginVersion'
        else:
            source_root = ROOT
            source_name = 'platform'
            bom = yaml.safe_load((ROOT / 'bom.yaml').read_text())
            rust_sha = checked_sha(bom['sources']['rust']['rev'], 'rust revision')
            recipe_path = ROOT / RECIPE
            version_key = 'nanofaasPluginVersion'
        source_sha = git_revision(source_root)
        distribution = load_distribution(args.distribution.resolve(), recipe_path, source_sha, rust_sha,
                                         source_name=source_name)
        if args.plugin_root:
            plugin = {'checkoutRevision': git_revision(args.plugin_root)}
        else:
            version = re.search(rf'^{version_key}=(.+)$',
                                (source_root / 'gradle.properties').read_text(encoding='utf-8'), re.MULTILINE)
            require(version, 'published Gradle plugin version is missing')
            plugin = {'publishedVersion': version[1]}
        docker = Docker(args.docker_socket)
        for reference, expected in distribution.images.items():
            actual = docker.call('image', 'inspect', '--format', '{{.Id}}', reference)
            require(actual == expected, f'image ID for {reference} differs from distribution.json')
        evidence = {f'{source_name}Revision': source_sha, 'rustRevision': rust_sha, 'plugin': plugin,
                    'recipe': distribution.recipe, 'images': distribution.images, 'rustArtifact': distribution.rust,
                    'effectiveModules': distribution.modules}
        if args.legacy_java_root:
            container = docker.call('create', '--pull=never', '--network', 'none', distribution.images[distribution.image])
            try:
                digest = container_binary_sha256(docker, container)
                require(digest == distribution.binary_sha256, 'image executable digest does not match the artifact manifest')
                evidence['imageBinarySha256'] = digest
            finally:
                docker.call('rm', container)
        else:
            probe_image = docker.call('image', 'inspect', '--format', '{{.Id}}', args.probe_image)
            evidence['docker'] = {name: exercise(docker, probe_image, distribution, case, name)
                                  for name, case in CASES.items()}
            evidence['kubernetes'] = 'pending'
        print(json.dumps(evidence, indent=2))
    except (OSError, ValueError, RuntimeError, KeyError, TypeError, yaml.YAMLError, subprocess.TimeoutExpired) as error:
        parser.exit(1, f'{parser.prog}: {error}\n')


if __name__ == '__main__':
    main()
