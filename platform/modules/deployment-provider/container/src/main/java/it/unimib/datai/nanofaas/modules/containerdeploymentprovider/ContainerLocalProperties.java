package it.unimib.datai.nanofaas.modules.containerdeploymentprovider;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

import java.time.Duration;

/**
 * @param cpuset the host CPUs every managed function container is pinned to, e.g. {@code "0-3"}.
 *               A per-function CPU limit caps each container separately, which on a machine with
 *               spare cores means the functions never actually compete — measured: two functions
 *               with four CPUs each on an eleven-core host shared a control plane and barely
 *               affected one another. Pinning them to the same cores is what makes the platform's
 *               capacity a quantity they have to divide, which is the premise the concurrency
 *               budget is built on.
 */
@ConfigurationProperties(prefix = "nanofaas.container-local")
public record ContainerLocalProperties(
        String runtimeAdapter,
        String bindHost,
        Duration readinessTimeout,
        Duration readinessPollInterval,
        String networkName,
        String cpuset,
        String namespace,
        boolean strictMemory
) {
    public ContainerLocalProperties(String adapter, String host, Duration timeout, Duration poll,
                                    String network, String cpuset, String namespace) {
        this(adapter, host, timeout, poll, network, cpuset, namespace, false);
    }

    public ContainerLocalProperties(String adapter, String host, Duration timeout, Duration poll,
                                    String network, String cpuset) {
        this(adapter, host, timeout, poll, network, cpuset, null);
    }

    public ContainerLocalProperties(String runtimeAdapter,
                                    String bindHost,
                                    Duration readinessTimeout,
                                    Duration readinessPollInterval) {
        this(runtimeAdapter, bindHost, readinessTimeout, readinessPollInterval, null, null);
    }

    public ContainerLocalProperties(String runtimeAdapter,
                                    String bindHost,
                                    Duration readinessTimeout,
                                    Duration readinessPollInterval,
                                    String networkName) {
        this(runtimeAdapter, bindHost, readinessTimeout, readinessPollInterval, networkName, null);
    }

    @ConstructorBinding
    public ContainerLocalProperties {
        if(namespace!=null && !namespace.matches("[a-z0-9][a-z0-9-]{0,62}")) throw new IllegalArgumentException("invalid local container namespace");
        if (runtimeAdapter == null || runtimeAdapter.isBlank()) {
            runtimeAdapter = "docker";
        }
        if (bindHost == null || bindHost.isBlank()) {
            bindHost = "127.0.0.1";
        }
        if (readinessTimeout == null) {
            readinessTimeout = Duration.ofSeconds(20);
        }
        if (readinessPollInterval == null) {
            readinessPollInterval = Duration.ofMillis(250);
        }
        requireNanosecondRange("nanofaas.container-local.readiness-timeout", readinessTimeout);
        requireNanosecondRange("nanofaas.container-local.readiness-poll-interval", readinessPollInterval);
        if (cpuset != null && cpuset.isBlank()) {
            cpuset = null;
        }
        if (networkName != null && networkName.isBlank()) {
            networkName = null;
        }
        // Docker's own formats; also turns an old call that passed a callback URL here into a startup error.
        if (networkName != null && !networkName.matches("[a-zA-Z0-9][a-zA-Z0-9_.-]*")) {
            throw new IllegalArgumentException("nanofaas.container-local.network-name is not a Docker network name: " + networkName);
        }
        if (cpuset != null && !cpuset.matches("[0-9]+(-[0-9]+)?(,[0-9]+(-[0-9]+)?)*")) {
            throw new IllegalArgumentException("nanofaas.container-local.cpuset must look like 0-3 or 0,2: " + cpuset);
        }
    }

    private static void requireNanosecondRange(String property, Duration value) {
        if (value.compareTo(Duration.ofNanos(Long.MAX_VALUE)) > 0) {
            throw new IllegalArgumentException(property + " must be at most " + Duration.ofNanos(Long.MAX_VALUE));
        }
    }
}
