package it.unimib.datai.nanofaas.syncqueueapi;

import it.unimib.datai.nanofaas.controlplaneapi.service.AdmissionRejectedException;

import java.util.Locale;
import java.util.Map;

/** A refusal translated into the synchronous queue's HTTP response and pressure signal. */
public class SyncQueueRejectedException extends AdmissionRejectedException {
    private final SyncQueueRejectReason reason;
    private final int retryAfterSeconds;

    public SyncQueueRejectedException(SyncQueueRejectReason reason, int retryAfterSeconds) {
        super(reason.pressure(), Map.of("Retry-After", Integer.toString(retryAfterSeconds),
                "X-Queue-Reject-Reason", reason.name().toLowerCase(Locale.ROOT)));
        this.reason = reason;
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public SyncQueueRejectReason reason() {
        return reason;
    }

    public int retryAfterSeconds() {
        return retryAfterSeconds;
    }
}
