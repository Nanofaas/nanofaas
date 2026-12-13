package it.unimib.datai.nanofaas.syncqueueapi;

import it.unimib.datai.nanofaas.controlplaneapi.service.AdmissionRejectedException.Pressure;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class SyncQueueRejectedExceptionTest {

    @Test
    void rejectionIsAStacklessControlSignalWithRetryInformation() {
        SyncQueueRejectedException exception = new SyncQueueRejectedException(SyncQueueRejectReason.EST_WAIT, 7);

        assertEquals(SyncQueueRejectReason.EST_WAIT, exception.reason());
        assertEquals(7, exception.retryAfterSeconds());
        assertEquals(0, exception.getStackTrace().length);
        assertNull(exception.getMessage());
        assertNull(exception.getCause());
    }

    @ParameterizedTest
    @CsvSource({"DEPTH,depth,CAPACITY", "EST_WAIT,est_wait,WAIT", "TIMEOUT,timeout,NONE"})
    void exposesWireHeadersAndPressure(SyncQueueRejectReason reason, String header, Pressure pressure) {
        var rejected = new SyncQueueRejectedException(reason, 7);

        assertEquals(pressure, rejected.pressure());
        assertEquals(Map.of("Retry-After", "7", "X-Queue-Reject-Reason", header), rejected.responseHeaders());
    }
}
