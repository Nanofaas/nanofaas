package it.unimib.datai.nanofaas.controlplane.sync;

import it.unimib.datai.nanofaas.controlplane.scheduler.InvocationTask;

/** The core's {@link SyncQueueGateway} when the sync-queue module is not selected. */
public enum NoOpSyncQueueGateway implements SyncQueueGateway {
    INSTANCE;

    @Override
    public void enqueueOrThrow(InvocationTask task) {
        throw new UnsupportedOperationException("Sync queue module not loaded");
    }

    @Override
    public boolean enabled() {
        return false;
    }

    @Override
    public int retryAfterSeconds() {
        return 2;
    }
}
