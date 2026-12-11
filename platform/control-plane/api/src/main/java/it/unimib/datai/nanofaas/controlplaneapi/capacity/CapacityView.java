package it.unimib.datai.nanofaas.controlplaneapi.capacity;

import it.unimib.datai.nanofaas.executionruntimeapi.FunctionGeneration;

/** Read-only view of one existing generation, including its physical drain. */
public interface CapacityView {
    FunctionGeneration generation();
    int inFlight();
    int configuredConcurrency();
    int effectiveConcurrency();
    boolean canDispatch();
}
