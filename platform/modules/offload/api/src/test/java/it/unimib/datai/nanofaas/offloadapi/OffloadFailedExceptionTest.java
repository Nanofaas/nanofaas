package it.unimib.datai.nanofaas.offloadapi;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OffloadFailedExceptionTest {

    @Test
    void preservesSupportedRemoteStatusesAndMapsOtherStatusesToBadGateway() {
        OffloadFailedException rateLimited = new OffloadFailedException("https://peer", 429, "3", "busy");
        OffloadFailedException timeout = new OffloadFailedException("https://peer", 504, null, "late");
        OffloadFailedException unsupported = new OffloadFailedException("https://peer", 418, null, "teapot");

        assertEquals(429, rateLimited.statusCode());
        assertEquals("3", rateLimited.retryAfter());
        assertFalse(rateLimited.gatewayTimeout());
        assertEquals(504, timeout.statusCode());
        assertTrue(timeout.gatewayTimeout());
        assertEquals(502, unsupported.statusCode());
    }
}
