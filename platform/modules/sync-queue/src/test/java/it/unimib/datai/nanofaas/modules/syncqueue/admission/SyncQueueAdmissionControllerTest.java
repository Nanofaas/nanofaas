package it.unimib.datai.nanofaas.modules.syncqueue.admission;

import it.unimib.datai.nanofaas.syncqueueapi.SyncQueueAdmissionResult;
import it.unimib.datai.nanofaas.syncqueueapi.SyncQueueRuntimeDefaults;
import it.unimib.datai.nanofaas.syncqueueapi.SyncQueueConfigSource;
import it.unimib.datai.nanofaas.syncqueueapi.SyncQueueRejectReason;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class SyncQueueAdmissionControllerTest {

    @Test
    void rejectsWhenDepthExceeded() {
        int maxDepth = 1;
        SyncQueueConfigSource configSource = configSource(new SyncQueueRuntimeDefaults(
                true, false, Duration.ofSeconds(2), Duration.ofSeconds(2), 2));
        WaitEstimator estimator = new WaitEstimator(Duration.ofSeconds(10), 3);
        SyncQueueAdmissionController controller = new SyncQueueAdmissionController(configSource, maxDepth, estimator);

        SyncQueueAdmissionResult result = controller.evaluate("fn", 1, Instant.parse("2026-02-01T00:00:10Z"));

        assertFalse(result.accepted());
        assertEquals(SyncQueueRejectReason.DEPTH, result.reason());
    }

    @Test
    void rejectsWhenEstimatedWaitTooHigh() {
        int maxDepth = 10;
        SyncQueueConfigSource configSource = configSource(new SyncQueueRuntimeDefaults(
                true, true, Duration.ofSeconds(2), Duration.ofSeconds(2), 2));
        WaitEstimator estimator = new WaitEstimator(Duration.ofSeconds(10), 3);
        Instant now = Instant.parse("2026-02-01T00:00:10Z");
        estimator.recordDispatch("fn", now.minusSeconds(9));
        estimator.recordDispatch("fn", now.minusSeconds(8));
        estimator.recordDispatch("fn", now.minusSeconds(7));
        SyncQueueAdmissionController controller = new SyncQueueAdmissionController(configSource, maxDepth, estimator);

        SyncQueueAdmissionResult result = controller.evaluate("fn", 6, now);

        assertFalse(result.accepted());
        assertEquals(SyncQueueRejectReason.EST_WAIT, result.reason());
    }

    @Test
    void acceptsWhenUnderLimits() {
        int maxDepth = 10;
        SyncQueueConfigSource configSource = configSource(new SyncQueueRuntimeDefaults(
                true, true, Duration.ofSeconds(30), Duration.ofSeconds(30), 2));
        WaitEstimator estimator = new WaitEstimator(Duration.ofSeconds(10), 3);
        Instant now = Instant.parse("2026-02-01T00:00:10Z");
        estimator.recordDispatch("fn", now.minusSeconds(9));
        estimator.recordDispatch("fn", now.minusSeconds(8));
        estimator.recordDispatch("fn", now.minusSeconds(7));
        SyncQueueAdmissionController controller = new SyncQueueAdmissionController(configSource, maxDepth, estimator);

        SyncQueueAdmissionResult result = controller.evaluate("fn", 1, now);

        assertTrue(result.accepted());
    }

    /** The limit is compared at sub-second precision: PT0.9S must not truncate to the
     * reject-everything zero, and PT1.9S must not be treated as 1 s. */
    @Test
    void subSecondMaxEstimatedWaitIsNotTruncated() {
        WaitEstimator estimator = new WaitEstimator(Duration.ofSeconds(10), 1);
        Instant now = Instant.parse("2026-02-01T00:00:10Z");
        for (int i = 0; i < 10; i++) {
            estimator.recordDispatch("fn", now.minusSeconds(9));
        }
        // 10 dispatches in a 10 s window: 1 per second, so depth n estimates n seconds.
        assertTrue(controllerWithMaxWait(Duration.ofMillis(900), estimator).evaluate("fn", 0, now).accepted());
        assertTrue(controllerWithMaxWait(Duration.ofMillis(1900), estimator).evaluate("fn", 1, now).accepted());
        assertFalse(controllerWithMaxWait(Duration.ofMillis(1900), estimator).evaluate("fn", 2, now).accepted());
        SyncQueueAdmissionResult zero = controllerWithMaxWait(Duration.ZERO, estimator).evaluate("fn", 0, now);
        assertFalse(zero.accepted());
        assertEquals(SyncQueueRejectReason.EST_WAIT, zero.reason());
    }

    @ParameterizedTest
    @ValueSource(ints = {900, 901})
    void usesOneConfigurationSnapshotForTheExactWaitBoundary(int estimatedWaitMillis) {
        Instant now = Instant.parse("2026-02-01T00:00:10Z");
        SyncQueueConfigSource config = mock(SyncQueueConfigSource.class);
        when(config.syncQueueRuntimeDefaults()).thenReturn(new SyncQueueRuntimeDefaults(
                true, true, Duration.ofMillis(900), Duration.ofSeconds(30), 2));
        // At 1000 dispatches/s each waiting invocation adds one millisecond.
        // Keep the estimator uninstrumented for the allocation regression test.
        WaitEstimator estimator = new WaitEstimator(Duration.ofSeconds(1), 1);
        for (int count = 0; count < 1000; count++) {
            estimator.recordDispatch("fn", now);
        }
        SyncQueueAdmissionController controller = new SyncQueueAdmissionController(config, 1000, estimator);

        SyncQueueAdmissionResult result = controller.evaluate("fn", estimatedWaitMillis, now);

        assertEquals(estimatedWaitMillis == 900, result.accepted());
        if (estimatedWaitMillis == 901) {
            assertEquals(SyncQueueRejectReason.EST_WAIT, result.reason());
        }
        verify(config).syncQueueRuntimeDefaults();
        verifyNoMoreInteractions(config);
    }

    private static SyncQueueAdmissionController controllerWithMaxWait(Duration maxWait, WaitEstimator estimator) {
        return new SyncQueueAdmissionController(configSource(new SyncQueueRuntimeDefaults(
                true, true, maxWait, Duration.ofSeconds(30), 2)), 10, estimator);
    }

    /** Serves immutable configuration for the case. */
    private static SyncQueueConfigSource configSource(SyncQueueRuntimeDefaults values) {
        return new SyncQueueConfigSource() {
            @Override public boolean syncQueueEnabled() { return values.enabled(); }
            @Override public boolean syncQueueAdmissionEnabled() { return values.admissionEnabled(); }
            @Override public Duration syncQueueMaxEstimatedWait() { return values.maxEstimatedWait(); }
            @Override public Duration syncQueueMaxQueueWait() { return values.maxQueueWait(); }
            @Override public int syncQueueRetryAfterSeconds() { return values.retryAfterSeconds(); }
        };
    }
}
