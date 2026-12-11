package it.unimib.datai.nanofaas.syncqueueapi;

/** Receives admission outcomes from the sync queue gateway. */
public interface SyncQueueAdmissionMetrics {
    void admitted(String functionName);
    void rejected(String functionName, SyncQueueRejectReason reason);
}
