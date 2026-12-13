package it.unimib.datai.nanofaas.controlplane.service;

import it.unimib.datai.nanofaas.controlplaneapi.service.AdmissionGateway;
import it.unimib.datai.nanofaas.executionruntimeapi.FunctionGeneration;
import it.unimib.datai.nanofaas.executionruntimeapi.InvocationTask;

import java.time.Instant;

/** Scheduler integration for an admission front that owns its own policy. */
public interface EngineAdmissionGateway extends AdmissionGateway {
    /** Publishes a retry only for the function generation already checked by the enqueuer. */
    boolean enqueue(InvocationTask task, Instant notBefore, FunctionGeneration generation);

    void recordDispatched(String functionName, Instant now);

    void functionRemoved(String functionName);
}
