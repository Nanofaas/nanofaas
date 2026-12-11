package it.unimib.datai.nanofaas.controlplane.sync;

import it.unimib.datai.nanofaas.syncqueueapi.SyncQueueConfigSource;
import it.unimib.datai.nanofaas.syncqueueapi.SyncQueueRuntimeDefaults;

import java.time.Duration;

/** The sync-queue configuration when the runtime-config module does not supply a dynamic one. */
record FixedSyncQueueConfigSource(SyncQueueRuntimeDefaults defaults) implements SyncQueueConfigSource {

    @Override
    public boolean syncQueueEnabled() {
        return defaults.enabled();
    }

    @Override
    public boolean syncQueueAdmissionEnabled() {
        return defaults.admissionEnabled();
    }

    @Override
    public Duration syncQueueMaxEstimatedWait() {
        return defaults.maxEstimatedWait();
    }

    @Override
    public Duration syncQueueMaxQueueWait() {
        return defaults.maxQueueWait();
    }

    @Override
    public int syncQueueRetryAfterSeconds() {
        return defaults.retryAfterSeconds();
    }
}
