package it.unimib.datai.nanofaas.controlplane.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.ClassPathResource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #303: Fabric8 8.0.0 logs a failed exec credential helper's whole output (an ExecCredential with
 * its token) at WARN from KubeConfigUtils, and a parse failure with an exception that can quote it.
 */
class CredentialLoggingConfigTest {

    @Test
    void fabric8KubeConfigWarningsAreNotLogged() throws Exception {
        var sources = new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yml"));

        assertThat(sources.getFirst().getProperty("logging.level.io.fabric8.kubernetes.client.internal.KubeConfigUtils"))
                .hasToString("ERROR");
    }
}
