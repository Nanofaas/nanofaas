package it.unimib.datai.nanofaas.sdk.lite.handler;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RuntimeControlTest {
    @Test
    void corpusDeadlineControlsAreRetained() {
        RuntimeLimits limits = new RuntimeLimits(1, 1_024, 1_024, 50, 100);

        assertEquals(50, limits.bodyReadTimeoutMs);
        assertEquals(100, limits.shutdownTimeoutMs);
    }
}
