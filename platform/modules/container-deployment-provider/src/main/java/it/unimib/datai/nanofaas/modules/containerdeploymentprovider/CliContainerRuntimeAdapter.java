package it.unimib.datai.nanofaas.modules.containerdeploymentprovider;

import it.unimib.datai.nanofaas.containerdeployment.LocalManagedDeploymentProvider;
import it.unimib.datai.nanofaas.containerdeployment.ContainerRuntimeAdapter;
import it.unimib.datai.nanofaas.containerdeployment.ContainerInstanceSpec;
import it.unimib.datai.nanofaas.containerdeployment.ManagedContainer;

import it.unimib.datai.nanofaas.common.model.ResourceQuantity;
import it.unimib.datai.nanofaas.common.model.ResourceSpec;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

final class CliContainerRuntimeAdapter implements ContainerRuntimeAdapter {

    private final String runtimeAdapter;
    private final CliCommandExecutor executor;
    private final String cpuset;
    private final String bindHost;

    /**
     * The host address to publish a function port on: {@code bindHost} is where the control plane
     * connects, and also where the port is bound when it is an IP literal ({@code localhost} binds
     * loopback). A name such as {@code host.docker.internal} cannot be bound, so the runtime's
     * default applies to it, as it did to every value before (#309).
     */
    static String publishAddress(String bindHost) {
        if (bindHost == null || bindHost.isBlank()) return null;
        String host = bindHost.strip();
        if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
        if (host.equalsIgnoreCase("localhost")) return "127.0.0.1";
        try {
            java.net.InetAddress.ofLiteral(host); // validates; the configured form is kept
            return host;
        } catch (IllegalArgumentException notAnAddress) {
            return null;
        }
    }
    private final PortAllocator portAllocator;
    private final boolean strictMemory;

    CliContainerRuntimeAdapter(String runtimeAdapter, CliCommandExecutor executor, String cpuset,
                               String bindHost, PortAllocator portAllocator) {
        this(runtimeAdapter, executor, cpuset, bindHost, portAllocator, false);
    }

    CliContainerRuntimeAdapter(String runtimeAdapter, CliCommandExecutor executor, String cpuset,
                               String bindHost, PortAllocator portAllocator, boolean strictMemory) {
        this.bindHost = bindHost;
        this.portAllocator = portAllocator;
        this.runtimeAdapter = runtimeAdapter == null || runtimeAdapter.isBlank() ? "docker" : runtimeAdapter.trim();
        this.executor = executor;
        this.cpuset = cpuset == null || cpuset.isBlank() ? null : cpuset.trim();
        this.strictMemory = strictMemory;
    }

    @Override
    public boolean isAvailable() {
        return executor.run(List.of(runtimeAdapter, "version")).isSuccess();
    }

    @Override
    public void pullImage(String image) {
        if(image.matches("sha256:[0-9a-f]{64}")) {
            var inspect=executor.run(List.of(runtimeAdapter,"image","inspect","--format","{{.Id}}",image));
            String id=inspect.isSuccess()?inspect.output().trim():"";
            // Docker prints the sha256: prefix; Podman prints the same 64 digits without it.
            if(!image.equals(id) && !image.equals("sha256:"+id)) throw new IllegalStateException("local immutable image ID unavailable or mismatched");
            return;
        }
        ExecutionResult result = executor.run(List.of(runtimeAdapter, "pull", image));
        if (!result.isSuccess()) {
            throw new IllegalStateException("Failed to pull image '" + image + "': " + result.output());
        }
    }

    @Override
    public ManagedContainer runContainer(ContainerInstanceSpec spec) {
        if (strictMemory && (spec.resources() == null || spec.resources().limits() == null
                || spec.resources().limits().memoryMiB() == null
                || spec.resources().limits().memoryMiB() <= 0)) {
            throw new IllegalArgumentException("strict memory requires a positive memory limit");
        }
        int hostPort = portAllocator.nextPort();

        List<String> command = new ArrayList<>();
        command.add(runtimeAdapter);
        command.add("run");
        command.add("-d");
        command.add("--name");
        command.add(spec.containerName());
        command.add("-p");
        String address = publishAddress(bindHost);
        String host = address == null ? "" : (address.contains(":") ? "[" + address + "]" : address) + ":";
        command.add(host + hostPort + ":8080");
        addResourceFlags(command, spec.resources());
        if (cpuset != null) {
            // Every function on the same cores, so the platform's capacity is something they
            // have to divide rather than something each is capped against independently.
            command.add("--cpuset-cpus");
            command.add(cpuset);
        }
        spec.env().entrySet().stream()
                .sorted(Map.Entry.comparingByKey(Comparator.naturalOrder()))
                .forEach(entry -> {
                    command.add("-e");
                    command.add(entry.getKey() + "=" + entry.getValue());
                });
        spec.labels().entrySet().stream()
                .sorted(Map.Entry.comparingByKey(Comparator.naturalOrder()))
                .forEach(entry -> {
                    command.add("--label");
                    command.add(entry.getKey() + "=" + entry.getValue());
                });
        command.add(spec.image());
        if (spec.command() != null && !spec.command().isEmpty()) {
            command.addAll(spec.command());
        }

        ExecutionResult result = executor.run(command);
        if (!result.isSuccess()) {
            if (result.output().contains("already in use") || result.output().contains("already exists")) {
                throw new it.unimib.datai.nanofaas.containerdeployment.ContainerNameConflictException(spec.containerName(), null);
            }
            throw new IllegalStateException("Failed to start container '" + spec.containerName() + "': " + result.output());
        }
        return new ManagedContainer(spec.containerName(),
                LocalManagedDeploymentProvider.replicaIndex(spec.containerName()), baseUrl(hostPort), true);
    }

    private void addResourceFlags(List<String> command, ResourceSpec resources) {
        if (resources == null) {
            return;
        }
        ResourceQuantity requests = resources.requests();
        ResourceQuantity limits = resources.limits();
        if (requests != null && requests.cpu() != null) {
            int shares = Math.max(2, requests.cpu().multiply(BigDecimal.valueOf(1024))
                    .setScale(0, RoundingMode.HALF_UP).intValueExact());
            command.add("--cpu-shares");
            command.add(Integer.toString(shares));
        }
        if (limits != null && limits.cpu() != null) {
            command.add("--cpus");
            command.add(limits.cpu().stripTrailingZeros().toPlainString());
        }
        if (requests != null && requests.memoryMiB() != null
                && (limits == null || !requests.memoryMiB().equals(limits.memoryMiB()))) {
            command.add("--memory-reservation");
            command.add(requests.memoryMiB() + "m");
        }
        if (limits != null && limits.memoryMiB() != null) {
            command.add("--memory");
            command.add(limits.memoryMiB() + "m");
            if (strictMemory) {
                command.add("--memory-swap");
                command.add(limits.memoryMiB() + "m");
            }
        }
    }

    @Override
    public void removeContainer(String containerName) {
        ExecutionResult removal = executor.run(List.of(runtimeAdapter, "rm", "-f", containerName));
        if (removal.isSuccess()) {
            return;
        }
        // An unsuccessful removal is idempotent only when a successful inventory proves absence.
        // Do not infer absence from daemon errors, timeouts or localized error text.
        ExecutionResult inventory = executor.run(List.of(runtimeAdapter, "ps", "-a", "--format", "{{.Names}}"));
        if (inventory.isSuccess() && inventory.output().lines().map(String::strip).noneMatch(containerName::equals)) {
            return;
        }
        IllegalStateException failure = new IllegalStateException("Failed to remove container '" + containerName + "': " + removal.output());
        if (!inventory.isSuccess()) {
            failure.addSuppressed(new IllegalStateException("Could not confirm container absence: " + inventory.output()));
        }
        throw failure;
    }

    @Override
    public List<ManagedContainer> listManagedContainers(String functionName) {
        ExecutionResult listing = executor.run(List.of(
                runtimeAdapter, "ps", "-a",
                "--filter", "label=" + LocalManagedDeploymentProvider.MANAGED_LABEL + "=true",
                "--filter", "label=" + LocalManagedDeploymentProvider.FUNCTION_LABEL + "=" + functionName,
                "--format", "{{.Names}}\t{{.State}}"));
        if (!listing.isSuccess()) {
            throw new IllegalStateException("Failed to list managed containers of '" + functionName + "': " + listing.output());
        }

        List<ManagedContainer> containers = new ArrayList<>();
        for (String line : listing.output().lines().toList()) {
            if (line.isBlank()) {
                continue;
            }
            int tab = line.indexOf('\t');
            String name = tab < 0 ? line.strip() : line.substring(0, tab);
            boolean running = tab >= 0 && running(line.substring(tab + 1).strip());
            containers.add(new ManagedContainer(
                    name,
                    LocalManagedDeploymentProvider.replicaIndex(name),
                    running ? baseUrl(publishedPort(name)) : null,
                    running));
        }
        return containers;
    }

    /**
     * Docker's {{.State}} says {@code running}; Podman 4.3 renders a running container as
     * {@code Up <duration> ago} and a paused or stopped one differently, so neither form is adopted.
     */
    private static boolean running(String state) {
        return "running".equalsIgnoreCase(state) || state.startsWith("Up ") && state.endsWith(" ago");
    }

    private String baseUrl(Integer hostPort) {
        return hostPort == null ? null : "http://" + bindHost + ":" + hostPort;
    }

    /**
     * The host port the container's 8080 is published on, or null when the runtime reports that it
     * is not published. A lookup that keeps failing for another reason is an error (#312): read as
     * an absence, it makes reconcile remove a running replica it merely could not observe.
     */
    private Integer publishedPort(String containerName) {
        ExecutionResult port = null;
        // A transient `docker port` miss (CLI hiccup) is retried briefly.
        for (int attempt = 0; attempt < 3; attempt++) {
            port = executor.run(List.of(runtimeAdapter, "port", containerName, "8080/tcp"));
            if (port.isSuccess()) {
                String output = port.output().strip();
                if (output.isEmpty()) return null;
                // Docker lists one line per address family; any of them names the port.
                String first = output.lines().findFirst().orElseThrow().strip();
                try {
                    return Integer.parseInt(first.substring(first.lastIndexOf(':') + 1));
                } catch (NumberFormatException _) {
                    throw new IllegalStateException("cannot read the published port of " + containerName + ": " + first);
                }
            }
            if (notPublished(port.output())) return null;
        }
        throw new IllegalStateException("cannot observe the published port of " + containerName + ": " + port.output());
    }

    /** Docker: "No public port '8080/tcp' published for x"; Podman: "failed to find published port". */
    private static boolean notPublished(String output) {
        String text = output == null ? "" : output.toLowerCase(java.util.Locale.ROOT);
        return text.contains("no public port") || text.contains("failed to find published port");
    }
}
