package it.unimib.datai.nanofaas.syncqueueapi;

/** Live reservation counts for the active sync queue profile. */
public interface SyncQueueDepth {
    int total();
    int forFunction(String functionName);
}
