package it.unimib.datai.nanofaas.modules.containerdeploymentprovider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class ContainerLocalPropertiesTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(1);
    private static final Duration POLL = Duration.ofMillis(10);

    @Test
    void acceptsDockerNetworkNamesAndCpusets() {
        var properties = new ContainerLocalProperties("docker", "127.0.0.1", TIMEOUT, POLL, "nano_faas.net-1", "0-1,3");
        assertThat(properties.networkName()).isEqualTo("nano_faas.net-1");
        assertThat(properties.cpuset()).isEqualTo("0-1,3");
    }

    /** Old calls passed the callback URL before the network: it would land in networkName and the network in cpuset. */
    @Test
    void rejectsTheArgumentsOfAnOldCallbackUrlCall() {
        String url = "http://host.docker.internal:8080/v1/internal/executions";
        assertThatThrownBy(() -> new ContainerLocalProperties("docker", "127.0.0.1", TIMEOUT, POLL, url))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("nanofaas.container-local.network-name");
        assertThatThrownBy(() -> new ContainerLocalProperties("docker", "127.0.0.1", TIMEOUT, POLL, null, "nanofaas"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("nanofaas.container-local.cpuset");
    }
}
