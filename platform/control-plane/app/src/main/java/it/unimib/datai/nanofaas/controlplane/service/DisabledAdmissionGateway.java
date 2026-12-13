package it.unimib.datai.nanofaas.controlplane.service;

import it.unimib.datai.nanofaas.controlplaneapi.service.AdmissionGateway;
import it.unimib.datai.nanofaas.executionruntimeapi.InvocationTask;

import java.time.Instant;

/** Fallback for an invocation host with no admission gateway. */
enum DisabledAdmissionGateway implements AdmissionGateway {
    INSTANCE;

    @Override
    public boolean enabled() {
        return false;
    }

    @Override
    public int retryAfterSeconds() {
        return 2;
    }

    @Override
    public void enqueueOrThrow(InvocationTask task) {
        throw new UnsupportedOperationException("Admission gateway unavailable");
    }

    @Override
    public boolean enqueue(InvocationTask task, Instant notBefore) {
        return false;
    }
}
