package it.unimib.datai.nanofaas.controlplaneapi.observation;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ExternalArrivalTest {
    @Test
    void arrivalPreservesOriginalRequestIdentity() {
        var event = new ExternalArrival("f", 1, Instant.parse("2026-10-04T10:00:00Z"), "original");
        assertEquals("original", event.requestId());
    }
}
