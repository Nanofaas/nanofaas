package it.unimib.datai.nanofaas.controlplaneapi.service;

import it.unimib.datai.nanofaas.executionruntimeapi.InvocationTask;

import java.time.Instant;
import java.util.Map;

/** Optional admission front for new and delayed work. */
public interface AdmissionGateway {
    boolean enabled();

    int retryAfterSeconds();

    /** The caller retains ownership when admission refuses the task. */
    void enqueueOrThrow(InvocationTask task);

    /** Returns true once ownership has transferred to the queue. */
    boolean enqueue(InvocationTask task, Instant notBefore);

    /** Translates the terminal outcome of work whose queue deadline expired. */
    default AdmissionRejectedException queueTimeout() {
        return new AdmissionRejectedException(AdmissionRejectedException.Pressure.NONE,
                Map.of("Retry-After", Integer.toString(retryAfterSeconds())));
    }
}
