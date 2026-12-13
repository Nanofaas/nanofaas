package it.unimib.datai.nanofaas.controlplaneapi.observation;

@FunctionalInterface
public interface ExternalArrivalObserver {
    void record(ExternalArrival arrival);
}
