package it.unimib.datai.nanofaas.controlplaneapi.service;

import java.util.Map;

/** Admission refusal with the pressure signal and response headers supplied by the admission front. */
public class AdmissionRejectedException extends RuntimeException {
    public enum Pressure { CAPACITY, WAIT, NONE }

    private final Pressure pressure;
    private final Map<String, String> responseHeaders;

    public AdmissionRejectedException(Pressure pressure, Map<String, String> responseHeaders) {
        super(null, null, false, false);
        this.pressure = pressure;
        this.responseHeaders = Map.copyOf(responseHeaders);
    }

    public Pressure pressure() {
        return pressure;
    }

    public Map<String, String> responseHeaders() {
        return responseHeaders;
    }
}
