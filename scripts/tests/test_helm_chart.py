from __future__ import annotations

import re
import shutil
import subprocess
from pathlib import Path

import pytest
import yaml


REPO_ROOT = Path(__file__).resolve().parents[2]
CHART = REPO_ROOT / "deploy" / "helm" / "nanofaas"


def render(template: str, *extra_args: str) -> str:
    return render_all("--show-only", template, *extra_args)


def render_all(*extra_args: str) -> str:
    return subprocess.check_output(
        ["helm", "template", "nanofaas", str(CHART), *extra_args], text=True, timeout=15
    )


def test_control_plane_pvc_is_enabled_by_default():
    out = render("templates/control-plane-pvc.yaml")
    assert "kind: PersistentVolumeClaim" in out
    assert "name: nanofaas-control-plane-data" in out
    assert 'storage: "1Gi"' in out


def test_control_plane_pvc_size_and_storage_class_are_configurable():
    out = render(
        "templates/control-plane-pvc.yaml",
        "--set",
        "controlPlane.persistence.size=2Gi",
        "--set",
        "controlPlane.persistence.storageClass=fast",
    )
    assert 'storage: "2Gi"' in out
    assert 'storageClassName: "fast"' in out


def test_existing_claim_suppresses_new_control_plane_pvc():
    out = render_all("--set", "controlPlane.persistence.existingClaim=my-claim")
    assert "name: nanofaas-control-plane-data" not in out
    assert 'claimName: "my-claim"' in out


def test_control_plane_deployment_mounts_registry_volume_and_sets_env():
    out = render("templates/control-plane-deployment.yaml")
    assert "mountPath: /var/lib/nanofaas" in out
    assert "name: NANOFAAS_REGISTRY_PATH" in out
    assert "value: /var/lib/nanofaas/functions.json" in out
    assert 'claimName: "nanofaas-control-plane-data"' in out


def test_control_plane_deployment_uses_existing_claim_when_set():
    out = render(
        "templates/control-plane-deployment.yaml",
        "--set",
        "controlPlane.persistence.existingClaim=my-claim",
    )
    assert 'claimName: "my-claim"' in out


def test_control_plane_runs_as_distroless_nonroot_with_fsgroup():
    out = render("templates/control-plane-deployment.yaml")
    assert "runAsUser: 65532" in out
    assert "runAsGroup: 65532" in out
    assert "fsGroup: 65532" in out


@pytest.mark.parametrize("value", ["false", "9999"])
def test_extra_env_preserves_string_values(value):
    deployment = yaml.safe_load(
        render(
            "templates/control-plane-deployment.yaml",
            "--set-string",
            "controlPlane.extraEnv[0].name=EXAMPLE_FLAG",
            "--set-string",
            f"controlPlane.extraEnv[0].value={value}",
        )
    )
    env = deployment["spec"]["template"]["spec"]["containers"][0]["env"]
    assert [entry["value"] for entry in env if entry["name"] == "EXAMPLE_FLAG"] == [value]


def test_invocation_capacity_env_values_render_as_integers():
    """A capacity the control plane binds to `long` must not render as a float.

    Helm decodes values.yaml through JSON, so a plain integer arrives as a
    float64 and `quote` prints large ones in scientific notation: 1048576
    becomes "1.048576e+06". The control plane refuses to start on that, the
    deployment crash-loops, and a Helm install dies on its timeout. The render
    is valid YAML either way, so nothing but the value itself gives it away.
    """
    out = render("templates/control-plane-deployment.yaml")
    rendered = re.findall(r"name: (NANOFAAS_INVOCATION_CAPACITY_\w+)\n\s+value: \"([^\"]+)\"", out)
    assert rendered, "no invocation-capacity env vars found in the deployment"
    assert [value for _, value in rendered if not value.isdigit()] == []


def test_io_worker_count_reaches_both_jvm_and_native_images():
    """A native binary ignores JAVA_TOOL_OPTIONS, so the count must also be an argument.

    Before the argument existed a native control plane at a one-core limit ran
    reactor-netty's default four event loops, not the one the chart derives.
    """
    for extra, expected in [
        ((), "1"),
        (("--set", "controlPlane.resources.limits.cpu=1500m"), "2"),
        (("--set", "controlPlane.jvm.ioWorkerCount=3"), "3"),
    ]:
        out = render("templates/control-plane-deployment.yaml", *extra)
        flag = f'-Dreactor.netty.ioWorkerCount={expected}"'
        assert re.search(r"args:\n\s+- \"" + re.escape(flag), out), out
        assert re.search(r"name: JAVA_TOOL_OPTIONS\n\s+value: \"" + re.escape(flag), out), out


def test_function_pods_get_no_callback_url_even_from_old_values():
    """Warm functions answer over HTTP, so the control plane no longer hands pods a callback URL."""
    for extra in ((), ("--set", "controlPlane.callbackUrl=http://proxy:1/cb")):
        out = render("templates/control-plane-deployment.yaml", *extra)
        assert "CALLBACKURL" not in out, out


def test_install_notes_warn_about_an_old_callback_url_value(tmp_path: Path):
    """The value has no effect any more, so the operator is told to remove it."""
    # Helm 3 install probes Kubernetes even in client dry runs. Expose the real
    # NOTES.txt through a temporary manifest so helm template can render it offline.
    chart = shutil.copytree(CHART, tmp_path / "nanofaas")
    probe = "templates/test-notes.yaml"
    (chart / probe).write_text(
        "apiVersion: v1\nkind: ConfigMap\nmetadata: {name: test-notes}\ndata:\n"
        '  notes: {{ include "nanofaas/templates/NOTES.txt" . | toJson }}\n'
    )

    def notes(*extra):
        result = subprocess.run(
            ["helm", "template", "nanofaas", str(chart), "--show-only", probe, *extra],
            capture_output=True,
            text=True,
        )
        assert result.returncode == 0, result.stderr
        return yaml.safe_load(result.stdout)["data"]["notes"]

    assert "callbackUrl" not in notes()
    assert "controlPlane.callbackUrl is no longer used" in notes(
        "--set", "controlPlane.callbackUrl=http://proxy:1/cb"
    )


def test_no_rendered_number_uses_scientific_notation():
    """The guard for whatever capacity the chart grows next."""
    assert re.search(r"[0-9]e[+-][0-9]", render_all()) is None


def test_cadvisor_scrape_keeps_resident_memory_in_both_modes():
    for mode, job_name in (("kubelet", "kubernetes-cadvisor"), ("daemonset", "nanofaas-cadvisor")):
        document = yaml.safe_load(
            render(
                "templates/prometheus-configmap.yaml",
                "--set",
                "prometheus.create=true",
                "--set",
                "prometheus.containerMetrics.enabled=true",
                "--set",
                f"prometheus.containerMetrics.mode={mode}",
            )
        )
        config = yaml.safe_load(document["data"]["prometheus.yml"])
        job = next(job for job in config["scrape_configs"] if job["job_name"] == job_name)
        keep_rules = [
            rule
            for rule in job["metric_relabel_configs"]
            if rule.get("action") == "keep" and rule.get("source_labels") == ["__name__"]
        ]
        assert keep_rules
        assert all(re.fullmatch(rule["regex"], "container_memory_rss") for rule in keep_rules), mode


def test_control_plane_may_watch_endpointslices():
    """The control plane picks the pod of every invocation from the function Service's EndpointSlices."""

    def rules(text):
        for document in yaml.safe_load_all(text):
            if document and document.get("kind") == "Role":
                yield from document.get("rules", [])

    def grants_endpointslice_watch(text):
        return any(
            "discovery.k8s.io" in rule.get("apiGroups", [])
            and "endpointslices" in rule.get("resources", [])
            and {"get", "list", "watch"} <= set(rule.get("verbs", []))
            for rule in rules(text)
        )

    assert grants_endpointslice_watch(render("templates/rbac.yaml"))


def test_control_plane_may_resize_pods_and_nothing_more_on_them():
    """PUT /v1/functions/{name}/cpu patches the pods' resize subresource, never the pods themselves."""
    role = next(document for document in yaml.safe_load_all(render("templates/rbac.yaml"))
                if document and document.get("kind") == "Role")
    verbs = {resource: rule["verbs"] for rule in role["rules"] for resource in rule["resources"]}

    assert verbs["pods/resize"] == ["patch"]
    assert "patch" not in verbs["pods"]


def test_reading_the_kubelets_is_a_permission_of_its_own():
    """Without it the control plane reports no CPU and memory of functions, and says why."""
    def cluster_rules(*settings):
        return [rule for document in yaml.safe_load_all(render_all("--set", "prometheus.create=false", *settings))
                if document and document["kind"] == "ClusterRole" for rule in document["rules"]]

    assert cluster_rules() == []
    assert cluster_rules("--set", "rbac.nodeMetrics=true,rbac.create=false") == []
    assert cluster_rules("--set", "rbac.nodeMetrics=true") == [
        {"apiGroups": [""], "resources": ["nodes/metrics"], "verbs": ["get"]}]
    role, binding = yaml.safe_load_all(render(
        "templates/node-metrics-rbac.yaml", "--set", "rbac.nodeMetrics=true,serviceAccount.name=mine", "--namespace", "lab"))
    assert binding["roleRef"]["name"] == role["metadata"]["name"]
    assert role["metadata"]["name"].endswith("-nanofaas-node-metrics")
    assert binding["subjects"] == [{"kind": "ServiceAccount", "name": "mine", "namespace": "nanofaas"}]


def test_chart_guide_commands():
    guide = (CHART / "README.md").read_text()
    for link in re.findall(r"\]\(([^)#:\s]+)\)", guide):
        assert (CHART / link).is_file(), link
    for block in re.findall(r"^```(?:bash|sh)\n(.*?)^```", guide, re.MULTILINE | re.DOTALL):
        subprocess.run(["bash", "-n"], input=block, text=True, check=True)
        for chart in re.findall(r"^helm (?:install|upgrade(?: --install)?) nanofaas ((?:deploy|helm)/\S+)", block, re.MULTILINE):
            assert (REPO_ROOT / chart / "Chart.yaml").is_file(), chart
