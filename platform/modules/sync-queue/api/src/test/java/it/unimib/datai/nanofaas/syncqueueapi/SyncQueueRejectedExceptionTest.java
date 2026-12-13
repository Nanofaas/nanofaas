package it.unimib.datai.nanofaas.syncqueueapi;

import org.junit.jupiter.api.Test;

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
}
