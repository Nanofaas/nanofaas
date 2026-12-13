package it.unimib.datai.nanofaas.controlplane.service;

import it.unimib.datai.nanofaas.controlplaneapi.service.AdmissionGateway;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class AdmissionGatewayConfigurationTest {
    @Test
    void registersFallbackQueueBeans() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.register(AdmissionGatewayConfiguration.class);
            context.refresh();

            assertThat(context.getBean(AdmissionGateway.class)).isSameAs(DisabledAdmissionGateway.INSTANCE);
        }
    }

    @Test
    void doesNotOverrideExplicitGateway() {
        AdmissionGateway customGateway = mock(AdmissionGateway.class);
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(AdmissionGateway.class, () -> customGateway);
            context.register(AdmissionGatewayConfiguration.class);
            context.refresh();

            assertThat(context.getBean(AdmissionGateway.class)).isSameAs(customGateway);
        }
    }
}
