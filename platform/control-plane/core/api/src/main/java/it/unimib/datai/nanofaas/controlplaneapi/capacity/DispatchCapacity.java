package it.unimib.datai.nanofaas.controlplaneapi.capacity;

import it.unimib.datai.nanofaas.executionruntimeapi.DispatchOwnership;
import it.unimib.datai.nanofaas.executionruntimeapi.FunctionGeneration;
import java.util.function.Consumer;

/** Capacity authority reused by optional queue consumers; no name-based release. */
public interface DispatchCapacity {
    CapacityView register(String functionName, int concurrency);
    void remove(String functionName);
    CapacityView state(String functionName);
    FunctionGeneration activeGeneration(String functionName);
    /** Acquires a slot of {@code generation}; {@code onReleased} runs once the lease gives it back. */
    DispatchOwnership tryAcquireLease(FunctionGeneration generation, Runnable onReleased);
    int configuredConcurrency(String functionName);
    int effectiveConcurrency(String functionName);
    int inFlight(String functionName);
    void setEffectiveConcurrency(String functionName, int concurrency);
    void addCapacityListener(Consumer<String> listener);
}
