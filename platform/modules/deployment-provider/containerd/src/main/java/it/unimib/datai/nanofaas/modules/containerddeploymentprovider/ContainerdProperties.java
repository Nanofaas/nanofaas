package it.unimib.datai.nanofaas.modules.containerddeploymentprovider;

import io.nanofaas.containerd.cni.CniContainerNetwork;
import io.nanofaas.containerd.spi.ContainerdClient;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

@ConfigurationProperties(prefix = "nanofaas.containerd")
public record ContainerdProperties(
        String socketPath,
        String namespace,
        String runtimeBinary,
        String networkName,
        Path cniPluginDirectory,
        Path cniConfigDirectory,
        Path cniCacheDirectory,
        Path stateDirectory,
        Duration cniPluginTimeout,
        Duration stopTimeout,
        Duration availabilityTimeout,
        Boolean systemdCgroup,
        String cgroupsPath,
        String cpuset,
        Duration readinessTimeout,
        Duration readinessPollInterval,
        Path registryHostsDirectory,
        String unrecordedCatalogNamespace
) {
    @ConstructorBinding
    public ContainerdProperties {
        Map<String, String> env = System.getenv();
        if (socketPath == null || socketPath.isBlank()) {
            socketPath = required(env, "XDG_RUNTIME_DIR") + "/containerd/containerd.sock";
        }
        String home = cniConfigDirectory == null || cniCacheDirectory == null || stateDirectory == null
                ? required(env, "HOME") : null;
        if (cniConfigDirectory == null) cniConfigDirectory = Path.of(home, ".config/cni/net.d");
        if (cniCacheDirectory == null) cniCacheDirectory = Path.of(home, ".local/share/nanofaas/cni");
        if (stateDirectory == null) stateDirectory = Path.of(home, ".local/share/nanofaas/containerd");
        if (cniPluginDirectory == null) cniPluginDirectory = Path.of("/opt/cni/bin");
        namespace = defaultString(namespace, "nanofaas");
        // Catalog records from before the namespace was recorded are attributed to this one.
        unrecordedCatalogNamespace = defaultString(unrecordedCatalogNamespace, "nanofaas");
        runtimeBinary = defaultString(runtimeBinary, "crun");
        networkName = defaultString(networkName, "nanofaas");
        cgroupsPath = defaultString(cgroupsPath, "user.slice");
        cniPluginTimeout = positive(cniPluginTimeout, Duration.ofSeconds(30), "nanofaas.containerd.cni-plugin-timeout");
        stopTimeout = positive(stopTimeout, Duration.ofSeconds(10), "nanofaas.containerd.stop-timeout");
        availabilityTimeout = positive(availabilityTimeout, Duration.ofSeconds(3), "nanofaas.containerd.availability-timeout");
        readinessTimeout = positive(readinessTimeout, Duration.ofSeconds(20), "nanofaas.containerd.readiness-timeout");
        readinessPollInterval = positive(readinessPollInterval, Duration.ofMillis(250), "nanofaas.containerd.readiness-poll-interval");
        systemdCgroup = systemdCgroup == null ? Boolean.TRUE : systemdCgroup;
        cpuset = blankToNull(cpuset);
        requireAbsolute(Path.of(socketPath), cniPluginDirectory, cniConfigDirectory, cniCacheDirectory, stateDirectory);
        if (registryHostsDirectory != null) requireAbsolute(registryHostsDirectory);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static void requireAbsolute(Path... paths) {
        for (Path path : paths) {
            if (!path.isAbsolute()) throw new IllegalArgumentException("containerd path must be absolute: " + path);
        }
    }

    public static ContainerdProperties defaults(Map<String, String> env) {
        String home = required(env, "HOME");
        String runtime = required(env, "XDG_RUNTIME_DIR");
        return new ContainerdProperties(runtime + "/containerd/containerd.sock", null, null, null,
                null, Path.of(home, ".config/cni/net.d"), Path.of(home, ".local/share/nanofaas/cni"),
                Path.of(home, ".local/share/nanofaas/containerd"), null, null, null, null, null,
                null, null, null, null, null);
    }

    /** Called once by the selected module's Spring configuration; the client is shared by all replicas. */
    public ContainerdClient newClient() {
        requireDirectory(cniPluginDirectory, "nanofaas.containerd.cni-plugin-directory");
        requireDirectory(cniConfigDirectory, "nanofaas.containerd.cni-config-directory");
        var builder = ContainerdClient.builder()
                .socketPath(socketPath)
                .namespace(namespace)
                .runtimeBinaryName(runtimeBinary)
                // Functions always run on overlayfs, whatever containerd-java defaults to. Native
                // copies every root filesystem and containerd prepares snapshots one at a time,
                // so replicas started together were created one after another.
                .snapshotter("overlayfs")
                .systemdCgroup(systemdCgroup)
                .stopTimeout(stopTimeout)
                .stateDirectory(stateDirectory)
                .network(CniContainerNetwork.builder()
                        .pluginDir(cniPluginDirectory)
                        .configDir(cniConfigDirectory)
                        .cacheDir(cniCacheDirectory)
                        .pluginTimeout(cniPluginTimeout)
                        .build());
        if (registryHostsDirectory != null) builder.registryHostsDirectory(registryHostsDirectory);
        return builder.build();
    }

    private static void requireDirectory(Path path, String setting) {
        if (!Files.isDirectory(path)) {
            throw new IllegalArgumentException(setting + " must point to an existing directory: " + path);
        }
    }

    private static String required(Map<String, String> env, String key) {
        String value = env.get(key);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(key + " is required for rootless containerd defaults; configure it or set explicit nanofaas.containerd paths");
        }
        return value;
    }

    private static String defaultString(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private static Duration positive(Duration value, Duration fallback, String name) {
        if (value == null) return fallback;
        if (value.isNegative() || value.isZero()) throw new IllegalArgumentException(name + " must be positive");
        if (value.compareTo(Duration.ofNanos(Long.MAX_VALUE)) > 0) {
            throw new IllegalArgumentException(name + " must be at most " + Duration.ofNanos(Long.MAX_VALUE));
        }
        return value;
    }
}
