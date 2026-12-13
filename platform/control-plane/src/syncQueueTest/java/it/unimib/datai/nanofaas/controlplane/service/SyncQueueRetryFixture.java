package it.unimib.datai.nanofaas.controlplane.service;

import it.unimib.datai.nanofaas.controlplane.capacity.FunctionCapacityRegistry;
import it.unimib.datai.nanofaas.scheduler.PendingWorkStore;
import it.unimib.datai.nanofaas.scheduler.SchedulerEngine;
import it.unimib.datai.nanofaas.syncqueueapi.SyncAdmissionPolicy;
import it.unimib.datai.nanofaas.syncqueueapi.SyncQueueAdmissionResult;
import it.unimib.datai.nanofaas.syncqueueapi.SyncQueueConfigSource;
import org.springframework.beans.factory.ObjectProvider;

import java.time.Clock;
import java.time.Duration;
import java.util.function.LongSupplier;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The sync module's admission front for the shared retry integration tests. */
public final class SyncQueueRetryFixture {
    private SyncQueueRetryFixture() {}

    public static EngineAdmissionGateway gateway(ObjectProvider<SchedulerEngine> engine,
            PendingWorkStore pending, FunctionCapacityRegistry capacity, LongSupplier sequence, Clock clock,
            Duration queueWait) {
        var config = mock(SyncQueueConfigSource.class);
        when(config.syncQueueMaxQueueWait()).thenReturn(queueWait);
        var policy = mock(SyncAdmissionPolicy.class);
        when(policy.evaluate(any(), anyInt(), any())).thenReturn(SyncQueueAdmissionResult.accepted(0));
        return new EngineSyncQueueGateway(config, policy, engine, pending, capacity, sequence,
                EngineInvocationEnqueuer.AdmissionProfile.SYNC_QUEUE, name -> {}, (name, reason) -> {}, clock);
    }
}
