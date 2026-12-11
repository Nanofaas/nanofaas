package it.unimib.datai.nanofaas.controlplane.sync;

import it.unimib.datai.nanofaas.syncqueueapi.SyncQueueConfigSource;
import it.unimib.datai.nanofaas.syncqueueapi.SyncQueueGateway;
import it.unimib.datai.nanofaas.syncqueueapi.SyncQueueRuntimeDefaults;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Fallback;

@Configuration
class SyncQueueDefaultsConfiguration {

    @Bean
    @ConditionalOnMissingBean(SyncQueueGateway.class)
    SyncQueueGateway syncQueueGateway() {
        return NoOpSyncQueueGateway.INSTANCE;
    }

    @Bean
    @Fallback
    SyncQueueRuntimeDefaults syncQueueRuntimeDefaults() {
        return SyncQueueRuntimeDefaults.defaults();
    }

    @Bean
    @Fallback
    SyncQueueConfigSource syncQueueConfigSource(SyncQueueRuntimeDefaults defaults) {
        return new FixedSyncQueueConfigSource(defaults);
    }
}
