# Deployment provider family

This directory groups the three managed-deployment backends. It is not a Gradle project and has no
`module.properties`: the plugin `io.github.nanofaas.build` descends into it and discovers each backend
from its own descriptor.

| Directory | Gradle project | Kind |
| --- | --- | --- |
| `k8s/` | `:control-plane-modules:k8s-deployment-provider` | selectable module, default backend |
| `container/` | `:control-plane-modules:container-deployment-provider` | selectable module (`container-local`, Docker-compatible) |
| `containerd/` | `:control-plane-modules:containerd-deployment-provider` | selectable module (rootless containerd) |
| `../../libs/deployment/container-runtime/` | `:container-deployment-runtime` | library shared by the three backends |
| `../../control-plane/core/deployment-api/` | `:deployment-provider-api` | contracts shared by all three backends |

The backends conflict with one another: select at most one, by its module ID (`-PcontrolPlaneModules=...`),
never by directory name. Each backend's `README.md` documents its configuration.
