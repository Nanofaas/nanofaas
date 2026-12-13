package it.unimib.datai.nanofaas.controlplane.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.mock.env.MockEnvironment;

class RemovedCallbackUrlWarningTest {

    @Test
    void namesEveryRemovedKeyStillSetInAnySpelling() {
        MockEnvironment environment = new MockEnvironment().withProperty("nanofaas.k8s.callbackUrl", "http://old");
        environment.getPropertySources().addLast(new SystemEnvironmentPropertySource(
                StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                Map.of("NANOFAAS_CONTAINERD_CALLBACKURL", "http://old")));

        assertThat(RemovedCallbackUrlWarning.setKeys(environment))
                .containsExactly("nanofaas.k8s.callback-url", "nanofaas.containerd.callback-url");
    }

    @Test
    void namesNothingWhenNoRemovedKeyIsSet() {
        assertThat(RemovedCallbackUrlWarning.setKeys(new MockEnvironment())).isEmpty();
    }
}
