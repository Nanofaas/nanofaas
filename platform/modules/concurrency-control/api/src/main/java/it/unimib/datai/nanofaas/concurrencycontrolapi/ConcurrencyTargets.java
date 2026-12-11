package it.unimib.datai.nanofaas.concurrencycontrolapi;

import java.util.OptionalInt;

/** Read-only view of the governor's per-replica in-flight target. */
public interface ConcurrencyTargets {
    OptionalInt targetInFlightPerPod(String functionName);
}
