package it.unimib.datai.nanofaas.concurrencycontrolapi;

import java.util.OptionalInt;

/** Read-only view of the governor's per-replica in-flight target. */
public interface ConcurrencyTargets {
    /** Empty before the first decision, after removal, or for function-wide BUDGETED and SOJOURN limits. */
    OptionalInt targetInFlightPerPod(String functionName);
}
