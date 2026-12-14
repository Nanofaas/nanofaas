package it.unimib.datai.nanofaas.modules.containerddeploymentprovider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.nio.file.Path;
import java.util.Map;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ContainerdPropertiesTest {
    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(ContainerdProperties.class)
    static class PropertiesConfiguration {}

    @Test
    void defaultsResolveFromServiceUserEnvironment() {
        var properties = ContainerdProperties.defaults(Map.of(
                "HOME", "/home/service", "XDG_RUNTIME_DIR", "/run/user/1000"));
        assertThat(properties.socketPath()).isEqualTo("/run/user/1000/containerd/containerd.sock");
        assertThat(properties.namespace()).isEqualTo("nanofaas");
        assertThat(properties.runtimeBinary()).isEqualTo("crun");
        assertThat(properties.networkName()).isEqualTo("nanofaas");
        assertThat(properties.cniConfigDirectory()).isEqualTo(Path.of("/home/service/.config/cni/net.d"));
        assertThat(properties.cniCacheDirectory()).isEqualTo(Path.of("/home/service/.local/share/nanofaas/cni"));
        assertThat(properties.stateDirectory()).isEqualTo(Path.of("/home/service/.local/share/nanofaas/containerd"));
        assertThat(properties.registryHostsDirectory()).isNull();
        assertThat(properties.systemdCgroup()).isTrue();
        assertThat(properties.cgroupsPath()).isEqualTo("user.slice");
    }

    /**
     * The native snapshotter copies the whole root filesystem for every container, and containerd
     * prepares snapshots one at a time: five replicas started together took 10 s to create instead
     * of 0.4 s on overlayfs. Root filesystems are overlayfs, and no setting brings native back.
     * Linux only: building the client needs Netty's epoll transport.
     */
    @Test
    @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
    void clientPreparesRootFilesystemsOnOverlayfs(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        Path plugins = java.nio.file.Files.createDirectories(dir.resolve("bin"));
        Path config = java.nio.file.Files.createDirectories(dir.resolve("net.d"));
        new ApplicationContextRunner()
                .withUserConfiguration(PropertiesConfiguration.class)
                .withPropertyValues(
                        "nanofaas.containerd.socket-path=" + dir.resolve("containerd.sock"),
                        "nanofaas.containerd.cni-plugin-directory=" + plugins,
                        "nanofaas.containerd.cni-config-directory=" + config,
                        "nanofaas.containerd.cni-cache-directory=" + dir.resolve("cache"),
                        "nanofaas.containerd.state-directory=" + dir.resolve("state"),
                        "nanofaas.containerd.snapshotter=native")
                .run(context -> {
                    try (var client = context.getBean(ContainerdProperties.class).newClient()) {
                        assertThat(client.snapshotter()).isEqualTo("overlayfs");
                    }
                });
    }

    @Test
    void missingRuntimeDirectoryHasActionableDiagnostic() {
        var environment = Map.of("HOME", "/home/service");
        assertThatThrownBy(() -> ContainerdProperties.defaults(environment))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("XDG_RUNTIME_DIR");
    }

    @Test
    void applicationContextBindsBootCanonicalEnvironmentForm() {
        new ApplicationContextRunner()
                .withUserConfiguration(PropertiesConfiguration.class)
                .withInitializer(context -> context.getEnvironment().getPropertySources().addFirst(
                        new SystemEnvironmentPropertySource("systemEnvironment", Map.ofEntries(
                                Map.entry("NANOFAAS_CONTAINERD_SOCKETPATH", "/run/user/4242/containerd/containerd.sock"),
                                Map.entry("NANOFAAS_CONTAINERD_NAMESPACE", "canonical-test"),
                                Map.entry("NANOFAAS_CONTAINERD_RUNTIMEBINARY", "test-crun"),
                                Map.entry("NANOFAAS_CONTAINERD_NETWORKNAME", "canonical-net"),
                                Map.entry("NANOFAAS_CONTAINERD_CNIPLUGINDIRECTORY", "/test/cni/bin"),
                                Map.entry("NANOFAAS_CONTAINERD_CNICONFIGDIRECTORY", "/test/cni/conf"),
                                Map.entry("NANOFAAS_CONTAINERD_CNICACHEDIRECTORY", "/test/cni/cache"),
                                Map.entry("NANOFAAS_CONTAINERD_STATEDIRECTORY", "/test/state"),
                                Map.entry("NANOFAAS_CONTAINERD_REGISTRYHOSTSDIRECTORY", "/daemon/certs.d"),
                                Map.entry("NANOFAAS_CONTAINERD_CNIPLUGINTIMEOUT", "19s"),
                                Map.entry("NANOFAAS_CONTAINERD_STOPTIMEOUT", "12s"),
                                Map.entry("NANOFAAS_CONTAINERD_AVAILABILITYTIMEOUT", "5s"),
                                Map.entry("NANOFAAS_CONTAINERD_SYSTEMDCGROUP", "false"),
                                Map.entry("NANOFAAS_CONTAINERD_CGROUPSPATH", "canonical.slice"),
                                Map.entry("NANOFAAS_CONTAINERD_CPUSET", "2-3"),
                                Map.entry("NANOFAAS_CONTAINERD_CALLBACKURL", "http://10.90.0.1:8080"),
                                Map.entry("NANOFAAS_CONTAINERD_READINESSTIMEOUT", "22s"),
                                Map.entry("NANOFAAS_CONTAINERD_READINESSPOLLINTERVAL", "350ms")))))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    ContainerdProperties properties = context.getBean(ContainerdProperties.class);
                    assertThat(properties.socketPath()).isEqualTo("/run/user/4242/containerd/containerd.sock");
                    assertThat(properties.namespace()).isEqualTo("canonical-test");
                    assertThat(properties.networkName()).isEqualTo("canonical-net");
                    assertThat(properties.runtimeBinary()).isEqualTo("test-crun");
                    assertThat(properties.cniPluginDirectory()).isEqualTo(Path.of("/test/cni/bin"));
                    assertThat(properties.cniConfigDirectory()).isEqualTo(Path.of("/test/cni/conf"));
                    assertThat(properties.cniCacheDirectory()).isEqualTo(Path.of("/test/cni/cache"));
                    assertThat(properties.stateDirectory()).isEqualTo(Path.of("/test/state"));
                    assertThat(properties.registryHostsDirectory()).isEqualTo(Path.of("/daemon/certs.d"));
                    assertThat(properties.cniPluginTimeout()).isEqualTo(java.time.Duration.ofSeconds(19));
                    assertThat(properties.stopTimeout()).isEqualTo(java.time.Duration.ofSeconds(12));
                    assertThat(properties.availabilityTimeout()).isEqualTo(java.time.Duration.ofSeconds(5));
                    assertThat(properties.systemdCgroup()).isFalse();
                    assertThat(properties.cgroupsPath()).isEqualTo("canonical.slice");
                    assertThat(properties.cpuset()).isEqualTo("2-3");
                    assertThat(properties.readinessTimeout()).isEqualTo(java.time.Duration.ofSeconds(22));
                    assertThat(properties.readinessPollInterval()).isEqualTo(java.time.Duration.ofMillis(350));
                });
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "availability-timeout", "cni-plugin-timeout", "stop-timeout",
            "readiness-timeout", "readiness-poll-interval"
    })
    void deadlineDurationsMustFitInNanoseconds(String property) {
        String name = "nanofaas.containerd." + property;
        var runner = new ApplicationContextRunner().withUserConfiguration(PropertiesConfiguration.class)
                .withPropertyValues("nanofaas.containerd.socket-path=/run/test/containerd.sock");
        runner.withPropertyValues(name + "=PT9223372036.854775807S")
                .run(context -> assertThat(context).hasNotFailed());
        runner.withPropertyValues(name + "=PT9223372036.854775808S")
                .run(context -> assertThat(context).hasFailed()
                        .getFailure().hasRootCauseInstanceOf(IllegalArgumentException.class)
                        .hasStackTraceContaining(name));
    }

    @Test
    void rejectsRelativeRegistryHostsDirectory() {
        new ApplicationContextRunner().withUserConfiguration(PropertiesConfiguration.class)
                .withPropertyValues("nanofaas.containerd.socket-path=/run/test/containerd.sock",
                        "nanofaas.containerd.registry-hosts-directory=certs.d")
                .run(context -> assertThat(context).hasFailed()
                        .getFailure().hasRootCauseInstanceOf(IllegalArgumentException.class)
                        .hasStackTraceContaining("containerd path must be absolute: certs.d"));
    }

    /** #344: the guide advertised NANOFAAS_CONTAINERD_BINDHOST, which nothing consumed. */
    @Test
    void theGuideDocumentsOnlyBoundSettingsAndNoUnusedBindHost() throws Exception {
        var components = java.util.Arrays.stream(ContainerdProperties.class.getRecordComponents())
                .map(c -> c.getName().toUpperCase(java.util.Locale.ROOT)).toList();
        String guide = java.nio.file.Files.readString(Path.of("../../../../docs/deployment-containerd.md"));
        var documented = java.util.regex.Pattern.compile("NANOFAAS_CONTAINERD_([A-Z]+)").matcher(guide)
                .results().map(m -> m.group(1)).distinct().toList();
        assertThat(documented).isNotEmpty();
        assertThat(components).containsAll(documented).doesNotContain("BINDHOST");
    }
}
