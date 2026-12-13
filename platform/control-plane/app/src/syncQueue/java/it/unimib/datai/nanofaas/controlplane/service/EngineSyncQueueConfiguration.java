package it.unimib.datai.nanofaas.controlplane.service;

import it.unimib.datai.nanofaas.controlplane.service.EngineInvocationEnqueuer.AdmissionProfile;
import it.unimib.datai.nanofaas.controlplaneapi.capacity.DispatchCapacity;
import it.unimib.datai.nanofaas.scheduler.PendingWorkStore;
import it.unimib.datai.nanofaas.scheduler.SchedulerEngine;
import it.unimib.datai.nanofaas.syncqueueapi.SyncAdmissionPolicy;
import it.unimib.datai.nanofaas.syncqueueapi.SyncQueueAdmissionMetrics;
import it.unimib.datai.nanofaas.syncqueueapi.SyncQueueConfigSource;
import it.unimib.datai.nanofaas.syncqueueapi.SyncQueueDepth;
import it.unimib.datai.nanofaas.syncqueueapi.SyncQueueEngineSettings;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import java.util.function.IntSupplier;
import java.util.function.LongSupplier;

/** Connects the selected sync queue module to the application scheduler. */
@AutoConfiguration(after = SchedulerConfiguration.class)
@ConditionalOnBean(SyncAdmissionPolicy.class)
public class EngineSyncQueueConfiguration {
    @Bean
    IntSupplier schedulerPendingCapacity(AdmissionProfile profile, SyncQueueEngineSettings settings) {
        return () -> profile == AdmissionProfile.SYNC_QUEUE
                ? settings.maxDepth() : SchedulerConfiguration.DEFAULT_MAX_PENDING;
    }

    @Bean
    SyncQueueDepth syncQueueDepth(PendingWorkStore store, AdmissionProfile profile) {
        return new SyncQueueDepth() {
            @Override
            public int total() {
                return profile == AdmissionProfile.SYNC_QUEUE ? store.reservedCount() : 0;
            }

            @Override
            public int forFunction(String functionName) {
                return profile == AdmissionProfile.SYNC_QUEUE ? store.reservedCount(functionName) : 0;
            }
        };
    }

    @Bean
    @Primary
    EngineSyncQueueGateway engineSyncQueueGateway(SyncQueueConfigSource configSource,
            SyncAdmissionPolicy policy, ObjectProvider<SchedulerEngine> engine,
            PendingWorkStore store, DispatchCapacity capacity, LongSupplier sequence,
            AdmissionProfile profile, SyncQueueAdmissionMetrics metrics) {
        return new EngineSyncQueueGateway(configSource, policy, engine, store, capacity,
                sequence, profile, metrics::admitted, metrics::rejected);
    }
}
