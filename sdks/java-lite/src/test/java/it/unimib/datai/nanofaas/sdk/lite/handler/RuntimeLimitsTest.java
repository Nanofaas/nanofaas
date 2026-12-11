package it.unimib.datai.nanofaas.sdk.lite.handler;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RuntimeLimitsTest {
    @Test
    void handlerReservationReleasesExactlyOnce() {
        RuntimeLimits limits = new RuntimeLimits(1, 32, 32);

        var handler = limits.tryReserveHandler();
        assertNotNull(handler);
        assertNull(limits.tryReserveHandler());

        handler.close();
        handler.close();

        assertEquals(0, limits.activeHandlers());
        assertNotNull(limits.tryReserveHandler());
    }

    @Test
    void rejectsInvalidLimits() {
        assertThrows(IllegalArgumentException.class, () -> new RuntimeLimits(0, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new RuntimeLimits(1, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> new RuntimeLimits(1, 1, 1, 0, 1));
    }
}
