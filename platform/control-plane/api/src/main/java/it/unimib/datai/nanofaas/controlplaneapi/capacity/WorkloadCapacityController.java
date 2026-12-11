package it.unimib.datai.nanofaas.controlplaneapi.capacity;

public interface WorkloadCapacityController {
    void setEffectiveConcurrency(String functionName, int concurrency);
}
