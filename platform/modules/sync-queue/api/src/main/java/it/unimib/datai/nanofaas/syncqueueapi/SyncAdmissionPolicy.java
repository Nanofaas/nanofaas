package it.unimib.datai.nanofaas.syncqueueapi;

import java.time.Instant;

/** Admission evaluation and dispatch feedback for the synchronous queue. */
public interface SyncAdmissionPolicy {
    SyncQueueAdmissionResult evaluate(String functionName, int depth, Instant now);

    void recordDispatched(String functionName, Instant now);

    void functionRemoved(String functionName);
}
