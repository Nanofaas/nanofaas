package it.unimib.datai.nanofaas.modules.k8s.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class KubernetesPropertiesTest {

    @ParameterizedTest
    @ValueSource(strings = {"Always", "IfNotPresent", "Never"})
    void acceptsEveryKubernetesPullPolicy(String policy) {
        assertThat(new KubernetesProperties("ns", policy).imagePullPolicy()).isEqualTo(policy);
    }

    @Test
    void defaultsToAlways() {
        assertThat(new KubernetesProperties("ns").imagePullPolicy()).isEqualTo("Always");
    }

    /** An old two-argument call passed the callback URL here; it must fail at startup, not at Deployment creation. */
    @Test
    void rejectsAValueKubernetesWouldRefuse() {
        assertThatThrownBy(() -> new KubernetesProperties("ns", "http://control-plane:8080/v1/internal/executions"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("nanofaas.k8s.image-pull-policy");
    }
}
