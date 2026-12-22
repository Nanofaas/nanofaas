# Docker Compose deployment

This deployment runs the nanoFaaS control plane and Prometheus on the named
`nanofaas` Docker network. Function replicas join the same network and are
reached through Docker DNS; their port `8080` is not published on the host.

Assemble `local-demo` (Java) or `local-demo-rust` (Rust) following the
platform README. Check the image ID in the corresponding
`build/recipes/<recipe>/distribution.json` before starting the deployment.
Use a separate project and catalog when switching implementations. Stop
the previous stack first because both stacks use the same network and ports.

```bash
# Java
docker compose -f deploy/compose/compose.yaml up -d

# Rust
NANOFAAS_CONTROL_PLANE_IMAGE=nanofaas/local-demo-rust/control-plane:local \
  docker compose -p nanofaas-rust -f deploy/compose/compose.yaml up -d
```

Set `NANOFAAS_CONTROL_PLANE_IMAGE` to select another compatible image with
the local container provider. For the optional offload load test, assemble the
image with the container provider, offload and sync-queue modules from the Java
revision in the BOM.

```bash
./gradlew assembleRecipe -Precipe=recipes/offload-loadtest.yaml
docker compose -f deploy/compose/offload-loadtest.yaml up -d
```

Both Compose services use `nanofaas/offload-loadtest-control-plane:local`.
Verify its ID in `build/recipes/offload-loadtest/distribution.json`.

The API is available on `http://localhost:8080`, management endpoints on
`http://localhost:8081`, and Prometheus on `http://localhost:9090`.

## Module settings

The recipe selects the container provider. Both images use
`NANOFAAS_CONTAINERLOCAL_RUNTIMEADAPTER=docker-java` on the named network.
Set `NANOFAAS_CONTAINERLOCAL_CPUSET` to pin workers to specific cores.
Compose also accepts the previous `NANOFAAS_CONTAINER_LOCAL_CPUSET` spelling.

Leave optional variables unset unless the image includes the relevant
module. Rust validates explicitly supplied options even when the value is
empty or `false`. This applies to the three `NANOFAAS_P2P_SHARE*` switches,
`NANOFAAS_SCHEDULER_STRATEGY` and the concurrency budget. If you previously
set `NANOFAAS_CONCURRENCY_CONTROL_TOTAL_BUDGET`, rename it to
`NANOFAAS_CONCURRENCYCONTROL_TOTALBUDGET` in your shell or Compose env file.

## Docker access

The control plane mounts `/var/run/docker.sock` and runs as `0:0`. Access to
that socket is effectively host-root access because the caller can create
privileged containers and mount host paths. Only use this deployment on a
trusted Docker host, and do not expose its control-plane API to untrusted
clients.

The network is created by Compose. If the control plane is started separately,
create a Docker network named `nanofaas` before configuring
`nanofaas.container-local.network-name=nanofaas`.

## Persistent function catalog

The control plane writes its function catalog to a named volume,
`control-plane-data`, mounted at `/var/lib/nanofaas`, with
`NANOFAAS_REGISTRY_PATH=/var/lib/nanofaas/functions.json`. The catalog survives
`docker compose down` and control-plane restarts; delete it explicitly with
`docker compose down -v` to reset state. The catalog stores function specs
including their environment variables in plaintext, so treat the volume as
sensitive and back it up.
