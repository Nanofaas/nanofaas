package it.unimib.datai.nanofaas.controlplane.service;

import it.unimib.datai.nanofaas.syncqueueapi.SyncQueueConfigSource;
import it.unimib.datai.nanofaas.syncqueueapi.SyncQueueRuntimeDefaults;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class SyncQueueAdmissionGatewayConfigurationTest {
    @Test
    void explicitRuntimeDefaultsAndConfigSourceTakePrecedenceOverFallbacks() {
        var defaults = new SyncQueueRuntimeDefaults(true, true, Duration.ofSeconds(3), Duration.ofSeconds(4), 5);
        var source = mock(SyncQueueConfigSource.class);

        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(SyncQueueRuntimeDefaults.class, () -> defaults);
            context.registerBean(SyncQueueConfigSource.class, () -> source);
            context.register(AdmissionGatewayConfiguration.class);
            context.refresh();

            assertThat(context.getBeansOfType(SyncQueueRuntimeDefaults.class).values()).containsExactly(defaults);
            assertThat(context.getBean(SyncQueueRuntimeDefaults.class)).isSameAs(defaults);
            assertThat(context.getBeansOfType(SyncQueueConfigSource.class).values()).containsExactly(source);
            assertThat(context.getBean(SyncQueueConfigSource.class)).isSameAs(source);
        }
    }
}
