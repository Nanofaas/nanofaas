package it.unimib.datai.nanofaas.syncqueueapi;

import it.unimib.datai.nanofaas.executionruntimeapi.InvocationTask;

/**
 * Core abstraction for optional sync-queue module integration.
 */
public interface SyncQueueGateway {

    void enqueueOrThrow(InvocationTask task);

    boolean enabled();

    int retryAfterSeconds();
}
