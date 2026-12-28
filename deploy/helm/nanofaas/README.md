# Nanofaas Helm Chart

This chart deploys the Nanofaas control-plane and (optionally) registers demo functions.

## Install

For a published chart, follow the [versioned installation guide](../../../docs/helm-releases.md).
Run the source examples below from the platform repository root. A managed Kubernetes
function requires a control plane built with `k8s-deployment-provider`.
The two local Docker demo images select a different provider.

```bash
helm install nanofaas deploy/helm/nanofaas --namespace nanofaas \
  --create-namespace --set namespace.create=false
```

For a new release, `--create-namespace` lets Helm prepare the namespace before storing its
release. Setting `namespace.create=false` deploys resources into the release
namespace and keeps the namespace outside the chart's lifecycle. Keep the
original namespace ownership setting when upgrading an existing deployment.

The configuration examples below update the same release with the same
chart version. They reuse its image, namespace settings and other values.

For a test cluster with preloaded images, set `controlPlane.image.pullPolicy`
to `Never` for the control plane. Configure the function image policy separately
in the values file. Both runtimes accept this setting when built with the
Kubernetes provider.

```yaml
controlPlane:
  extraEnv:
    - name: NANOFAAS_K8S_IMAGEPULLPOLICY
      value: IfNotPresent
```

## Generate values from a distribution

Use Python 3.12 or later and the complete distribution from the recipe build.
For JVM, GraalVM native and Rust, run the following from the platform checkout.

```bash
python3 scripts/helm_values.py "$DISTRIBUTION_DIR/distribution.json" > control-plane-values.json &&
  helm template nanofaas deploy/helm/nanofaas -f control-plane-values.json --set demos.enabled=false
```

The converter reads a schema v2 report with one control plane and a tagged,
single-platform image. It requires a local image ID for `built` and `published`,
plus a registry digest for `published`. The output preserves the tag. Verify
the image identity on the deployment node before use.

For Rust, keep the `control-plane/` directory beside the report. The converter
checks the recorded manifest and binary hashes, source revision and module IDs
before reading the qualified module identities from the manifest. Set namespace,
resources and secrets separately when deploying.

## Module selection

For Java and Rust, set `controlPlane.modules` to the effective module identities.
Use `[]` for a core image without queues or P2P. Omitting the list is supported
only for legacy Java images and keeps their scheduler and P2P environment settings.
The P2P sharing values apply when the artifact supports P2P. The built-in
`async-queue` and `sync-queue` modules support `per-function` and
`shared-queue` respectively. An empty `controlPlane.scheduler.strategy` lets
the binary select its default. Set an explicit strategy only when the image
provides it.

For external modules, pass `--module-capabilities FILE` with a JSON object keyed
by their full `id@origin` identities. Each entry can declare
`p2pDiscovery: true` and a list of supported `schedulerStrategies`. Use an empty
object for an external module that provides neither input. For example, an
external queue that exposes `external-fifo` can declare
`{"example-queue@/path/to/module":{"schedulerStrategies":["external-fifo"]}}`.

## Rust control plane

For a fresh Rust installation use the following command in place of the
Java install above.

The chart defaults to `controlPlane.runtime: java` for JVM and GraalVM native
images. For a Rust image, generate values from the directory containing the
`nanofaas-control-plane` binary and its schema v1 `artifact-manifest.json`.
Use the repository and tag of the image that packages that binary.

```bash
python3 scripts/rust-helm-values.py "$ARTIFACT_DIR" \
  --repository registry.example/nanofaas/control-plane-rust --tag verified \
  > rust-values.json
helm install nanofaas deploy/helm/nanofaas -f rust-values.json \
  --namespace nanofaas --create-namespace --set namespace.create=false --set demos.enabled=false
```

The generator verifies the binary SHA-256, the requested and effective module
selections, and the source entry for each identity before emitting values. The
Rust profile requires an explicit image repository, tag and module list. Use
`[]` for the core artifact. Enable the demo hook when the Rust image includes
the Kubernetes deployment provider and the demo images are available.

To check the actual startup inputs without starting a service, point the test
at executable Rust artifacts for the current host. Supply a core artifact and
one built with `async-queue,sync-queue`.

```bash
NANOFAAS_REQUIRE_RUST_HELM_ARTIFACTS=1 RUST_CORE_DIR="$CORE_ARTIFACT_DIR" \
  RUST_QUEUES_DIR="$QUEUES_ARTIFACT_DIR" \
  python3 -m pytest scripts/tests/test_helm_rust.py -k test_rust_rendered_config
```

## Prometheus Metrics

The control plane exposes `GET /actuator/prometheus` on the Service's
`actuator` port, which defaults to `8081`.

### Bundled Prometheus (recommended for dev/POC)

By default, the chart also installs an internal Prometheus instance (`prometheus.create=true`) configured with
Kubernetes service discovery to scrape any annotated Pods/Services in the Nanofaas namespace.

Disable bundled Prometheus:

```bash
helm upgrade nanofaas deploy/helm/nanofaas --namespace nanofaas --reuse-values --set prometheus.create=false
```

### HPA External Metrics

The control plane creates an HPA only for functions registered with
`scalingConfig.strategy: HPA`. Enable the shared Prometheus Adapter alongside
bundled Prometheus when such functions are used:

```bash
helm upgrade nanofaas deploy/helm/nanofaas --namespace nanofaas --reuse-values \
  --set hpa-metrics-adapter.enabled=true
```

The adapter exposes `function_in_flight` as the `nanofaas_in_flight` external
metric, filtered by the function label. It remains disabled for deployments
that do not use HPA.

### External Prometheus Scrape

The chart adds classic Prometheus scrape annotations to the control-plane Service/Pod template
(`prometheus.scrape.enabled=true`).

If you are using Prometheus Operator, you can enable a `ServiceMonitor` (requires the CRD):

```bash
helm upgrade nanofaas deploy/helm/nanofaas --namespace nanofaas --reuse-values --set prometheus.serviceMonitor.enabled=true
```

### CPU and memory of functions

With `nanofaas.metrics.profile=advanced`, or with their names in `nanofaas.metrics.keep`, the
control plane reports the CPU and memory of each function (`function_cpu_seconds_total` and the
others). On Kubernetes it reads them from the kubelets, which needs a permission of its own:

```bash
helm upgrade nanofaas deploy/helm/nanofaas --namespace nanofaas --reuse-values --set rbac.nodeMetrics=true
```

This creates a ClusterRole with `get` on `nodes/metrics`. It is off by default because it covers
the whole cluster: it shows the usage of every pod, not only functions. Without it the control
plane works as before and its log names the missing permission. The certificate of the kubelets
must be signed by the authority of the cluster, as in k3s.

### Container Metrics (cAdvisor)

Per-function CPU/RAM comparisons (for example in runtime A/B experiments) should use container metrics.
The chart exposes an optional `prometheus.containerMetrics` block with two modes:

- `mode=kubelet` (recommended on k3s): scrape kubelet `/metrics/cadvisor` via apiserver proxy.
- `mode=daemonset`: deploy a dedicated `nanofaas-cadvisor` DaemonSet and scrape it.

Enable kubelet mode:

```bash
helm upgrade nanofaas deploy/helm/nanofaas --namespace nanofaas --reuse-values \
  --set prometheus.containerMetrics.enabled=true \
  --set prometheus.containerMetrics.mode=kubelet
```

Enable daemonset mode:

```bash
helm upgrade nanofaas deploy/helm/nanofaas --namespace nanofaas --reuse-values \
  --set prometheus.containerMetrics.enabled=true \
  --set prometheus.containerMetrics.mode=daemonset
```

Legacy key `prometheus.kubeletResourceMetrics.*` is still supported for backward compatibility, but deprecated.

## Demo Functions (DEPLOYMENT mode)

When `demos.enabled=true`, a Helm hook Job runs after install/upgrade and registers demo functions via:

- `POST /v1/functions` on the control-plane service

Bootstrap creates missing demos and preserves already registered functions,
including user edits. On HTTP 409 the hook verifies that the named function can
be read with GET before continuing; other HTTP failures and transport errors
fail the Job. A retry after partial registration therefore converges, and an
upgrade with the same registry PVC does not overwrite or redeploy existing
demos. To change an existing demo, use the function API explicitly; changing
`demos.functions` alone affects only names that have not been registered yet.

In `DEPLOYMENT` mode the control-plane will provision Kubernetes resources for each function.

Disable demos:

```bash
helm upgrade nanofaas deploy/helm/nanofaas --namespace nanofaas --reuse-values --set demos.enabled=false
```

## Control-plane upgrades

The control plane owns execution records, queues and scheduler state in memory.
The chart requires `controlPlane.replicaCount: 1` and uses a `Recreate` rollout:
the old pod stops before its replacement starts during an upgrade. Expect API
downtime while the replacement starts and restores its function catalog. The PVC
preserves the function catalog; it does not preserve queued/running executions or
pending callbacks. In-flight work may have produced side effects even if its
result becomes unavailable. Clients must handle retries and idempotency and
should drain work before a planned upgrade when completion matters.

`Recreate` prevents overlap during Deployment upgrades; it is not a general
fencing mechanism for node partitions, forced deletion or other Kubernetes
replacement events.

### Java registrations require an explicit execution mode for external endpoints

Before upgrading, check manifests that supply `endpointUrl` and omit
`executionMode` or set it to `DEPLOYMENT`. For an existing HTTP service,
set `executionMode: EXTERNAL`. For a managed function, deploy a control plane
with the intended provider. If the provider is unavailable, new registrations
return HTTP 503 even with an endpoint. Existing catalog entries keep their
recorded execution mode.

### After 0.24.0: the CPU of a running function can change

`PUT /v1/functions/{name}/cpu` resizes the pods of a function in place, without
restarting them. The control plane needs `patch` on `pods/resize`, which the
chart's Role grants; a Role managed outside the chart must add it. The cluster
must run Kubernetes 1.33 or newer. Without either, that request answers 503 and
says what is missing; everything else keeps working.

### After 0.23.0: function Services become headless

The control plane now picks the pod of every invocation itself, from the ready
endpoints of the function's Service, instead of sending it to the Service's
virtual IP. Function Services are created with `clusterIP: None`. On the first
start after the upgrade, each existing ClusterIP Service is deleted and created
again as headless (`clusterIP` cannot be changed in place); while that happens
the function briefly has no pod to dispatch to. The control plane needs
`get`, `list` and `watch` on `discovery.k8s.io/endpointslices`, which the
chart's Role grants; a Role managed outside the chart must add it. The
registration API no longer reports an `endpointUrl` for Kubernetes functions.

### Removed after 0.23.0: the physical input-copy quota

Invocation payloads are now retained as immutable JSON text and read in place, so
no dispatch attempt makes a copy of its input any more, and the quota that bounded
those copies is gone. Before upgrading past 0.23.0:

- remove `controlPlane.invocationCapacity.physicalInputCopyBytesGlobal` and
  `physicalInputCopyBytesPerFunction` from your values: the schema now rejects them;
- remove `maxPhysicalInputCopyBytesGlobal` and `maxPhysicalInputCopyBytesPerFunction`
  from any `control-plane` runtime-config patch: they are now rejected;
- drop dashboards and alerts on `invocation_physical_input_copy_bytes`: the metric
  is no longer exported;
- clients matching the 429 body `"resource":"input_copy"` will no longer see it;
  `execution`, `input` and `waiter` are unchanged.

Retained input is also counted differently: a structured payload is charged its JSON
text size rather than the size of its in-memory object tree, roughly a ninth for
typical documents. The same `canonical-input-bytes-*` quotas therefore admit more work.

## Listening ports

`controlPlane.service.ports.http` and `.actuator` configure both the Service ports
and the application's listeners. Java uses `SERVER_PORT` and
`MANAGEMENT_SERVER_PORT`. Rust uses `--listen` and `--management-listen` on
`0.0.0.0`. Container ports, health probes and demo bootstrap follow those
values. To use non-default ports, run:

```bash
helm upgrade nanofaas deploy/helm/nanofaas --namespace nanofaas --reuse-values \
  --set controlPlane.service.ports.http=18080 \
  --set controlPlane.service.ports.actuator=18081
```

The chart rejects these two environment keys in `controlPlane.extraEnv` to avoid
duplicate or inconsistent port definitions. Function pods answer over HTTP and get
no callback URL; a `controlPlane.callbackUrl` left in old values has no effect, and
the install notes warn about it.
