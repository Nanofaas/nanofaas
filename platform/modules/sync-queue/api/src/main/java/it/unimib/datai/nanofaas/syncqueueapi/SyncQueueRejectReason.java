package it.unimib.datai.nanofaas.syncqueueapi;

import it.unimib.datai.nanofaas.controlplaneapi.service.AdmissionRejectedException.Pressure;

public enum SyncQueueRejectReason {
    DEPTH(Pressure.CAPACITY),
    EST_WAIT(Pressure.WAIT),
    TIMEOUT(Pressure.NONE);

    private final Pressure pressure;

    SyncQueueRejectReason(Pressure pressure) {
        this.pressure = pressure;
    }

    Pressure pressure() {
        return pressure;
    }
}
