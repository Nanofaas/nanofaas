package it.unimib.datai.nanofaas.modules.syncqueue.admission;

import it.unimib.datai.nanofaas.modules.syncqueue.config.SyncQueueProperties;
import it.unimib.datai.nanofaas.syncqueueapi.SyncAdmissionPolicy;
import it.unimib.datai.nanofaas.syncqueueapi.SyncQueueConfigSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Instant;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

@Configuration(proxyBeanMethods = false)
public class SyncQueueAdmissionConfiguration {
    @Bean
    WaitEstimator syncQueueWaitEstimator(SyncQueueProperties properties) {
        return new WaitEstimator(properties.throughputWindow(), properties.perFunctionMinSamples());
    }

    @Bean
    SyncAdmissionPolicy syncQueueAdmissionController(SyncQueueConfigSource configSource,
            SyncQueueProperties properties, WaitEstimator estimator) {
        return new SyncQueueAdmissionController(configSource, properties.maxDepth(), estimator);
    }

    @Bean(destroyMethod = "shutdown")
    @SuppressWarnings("FutureReturnValueIgnored")
    ScheduledExecutorService syncQueueEstimatorMaintenance(WaitEstimator estimator) {
        var executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "nanofaas-sync-queue-estimator-maintenance");
            thread.setDaemon(true);
            return thread;
        });
        executor.scheduleWithFixedDelay(() -> estimator.maintain(Instant.now()),
                500L, 500L, TimeUnit.MILLISECONDS);
        return executor;
    }
}
