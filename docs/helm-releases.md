# Versioned Kubernetes installs

Use the [source chart](../deploy/helm/nanofaas/README.md) for development.
The public release channel is a Helm repository on GitHub Pages. Check
that the requested version appears in the index before installing. A
candidate on a pull request is not a stable release.

```sh
helm repo add nanofaas https://nanofaas.github.io/charts
helm repo update nanofaas
helm search repo nanofaas/nanofaas --versions
helm install nanofaas nanofaas/nanofaas --version 0.24.0 \
  --namespace nanofaas --create-namespace --set namespace.create=false --wait
```

For an existing release, review the new defaults and carry over your own
overrides, including the original namespace ownership setting. Back up
the function catalog first. For example, to upgrade a release installed
as above with an additional operator values file, run

```sh
helm upgrade nanofaas nanofaas/nanofaas --version 0.24.0 \
  --namespace nanofaas --set namespace.create=false -f overrides.yaml --wait
kubectl -n nanofaas rollout status deployment/nanofaas-control-plane
helm history nanofaas -n nanofaas
```

Use `helm rollback nanofaas REVISION -n nanofaas --wait` to restore a
previous Helm revision. This does not restore persistent data.

Chart 0.24.0 targets Java control plane 0.24.0. Its default image is
`ghcr.io/miciav/nanofaas/control-plane:v0.24.0@sha256:0e1d4e1bbed608dbcc0cb7ad95d346272216c0fcc260b4cf05c7281d33eebbae`.
The digest selects the image. Overriding it requires checking the provider
and module selection again. Demos and bundled Prometheus are off in the
package. The archive includes the two optional dependencies from
`Chart.lock`. Chart fixes get a new chart version even when `appVersion`
stays the same. Standalone Docker and containerd use their own installers.

## Prepare a release

Use a clean checkout of the website containing all prior archives and its
index. The platform vendors the output of `helm dependency build` so
packaging works offline. To refresh dependencies, add the
`prometheus-community` repository from `Chart.yaml`, run
`helm dependency build deploy/helm/nanofaas` and review the diff before
packaging. Keep the lock file and vendored archives together.

```sh
uv run --no-project --with pyyaml python scripts/package_chart.py \
  ../nanofaas.github.io/charts --version 0.24.0 \
  --image ghcr.io/miciav/nanofaas/control-plane@sha256:0e1d4e1bbed608dbcc0cb7ad95d346272216c0fcc260b4cf05c7281d33eebbae
```

The command stages files only and refuses an existing version. Review
the index diff and install the exact archive on a disposable cluster.
Verify an upgrade with a changed pod template. Promote both files together
through a separate website PR. After deployment, pull the indexed
version without credentials, compare its SHA-256 with the tested archive
and repeat the install from a clean Helm client.
