package it.unimib.datai.nanofaas.modules.autoscaler;

import it.unimib.datai.nanofaas.autoscalerapi.ScalingDecision;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ScalingDecisionMetricsTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final ScalingDecisionMetrics metrics = new ScalingDecisionMetrics(registry);

    @BeforeEach
    void registerFunction() {
        metrics.register("echo");
    }

    private void record(ScalingDecision decision) {
        metrics.recordDecision(metrics.registration("echo"), decision);
    }

    private double gauge(String name) {
        return registry.get(name).tag("function", "echo").gauge().value();
    }

    @Test
    void aCappedDecisionIsDistinguishableFromAMetricThatStoppedRising() {
        // The case that could not be diagnosed before: the deployment sits at
        // maxReplicas, and the replica count alone cannot say whether the ratio
        // asked for exactly that or for far more.
        record(new ScalingDecision(5, 18, 5, 5, 3.65, false));

        assertEquals(18.0, gauge("function_scaling_recommended_replicas"));
        assertEquals(5.0, gauge("function_scaling_desired_replicas"));
        assertEquals(1.0, gauge("function_scaling_limited"));
    }

    @Test
    void anUncappedDecisionReportsNoLimit() {
        record(new ScalingDecision(1, 3, 3, 3, 3.0, false));

        assertEquals(3.0, gauge("function_scaling_recommended_replicas"));
        assertEquals(3.0, gauge("function_scaling_desired_replicas"));
        assertEquals(0.0, gauge("function_scaling_limited"));
    }

    @Test
    void theRatioSurvivesAsMilliUnitsRatherThanBeingRoundedAway() {
        // 3.65 is the ratio a 365 req/s load produces against a target of 100.
        // Rounded to an integer gauge it would read 4, which is a different number.
        record(new ScalingDecision(1, 4, 4, 4, 3.65, false));

        assertEquals(3650.0, gauge("function_scaling_ratio_milli"));
    }

    @Test
    void aScaledRatioAboveIntRangeIsNotWrappedNegative() {
        // Sample 1.0 against target 0.0000004: ratio 2.5e6, scaled 2.5e9 > Integer.MAX_VALUE.
        record(new ScalingDecision(1, 4, 4, 4, 1.0 / 0.0000004, false));

        assertEquals(2_500_000_000.0, gauge("function_scaling_ratio_milli"));
    }

    @Test
    void recordingTwiceUpdatesInPlaceRatherThanRegisteringAgain() {
        record(new ScalingDecision(1, 2, 2, 2, 2.0, false));
        record(new ScalingDecision(2, 7, 5, 5, 3.5, false));

        assertEquals(1, registry.find("function_scaling_desired_replicas").gauges().size());
        assertEquals(5.0, gauge("function_scaling_desired_replicas"));
    }

    @Test
    void latestTracksRecordedDecisionsWithoutCreatingMeters() {
        assertEquals(java.util.Optional.empty(), metrics.latest("echo"));
        assertEquals(0, registry.getMeters().size());
        var first = new ScalingDecision(1, 2, 2, 2, 2.0, false);
        var second = new ScalingDecision(2, 7, 5, 5, 3.5, false);
        record(first);
        org.junit.jupiter.api.Assertions.assertSame(first, metrics.latest("echo").orElseThrow());
        record(second);
        org.junit.jupiter.api.Assertions.assertSame(second, metrics.latest("echo").orElseThrow());
        metrics.remove("echo");
        assertEquals(java.util.Optional.empty(), metrics.latest("echo"));
        assertEquals(0, registry.getMeters().size());
    }

    @Test
    void aLateDecisionCannotRecreateMetersOrLeakIntoASameNameReplacement() {
        var old = metrics.registration("echo");
        var decision = new ScalingDecision(1, 2, 2, 2, 2.0, false);
        metrics.remove("echo");
        metrics.recordDecision(old, decision);
        assertEquals(java.util.Optional.empty(), metrics.latest("echo"));
        assertEquals(0, registry.getMeters().size());

        metrics.register("echo");
        metrics.recordDecision(old, decision);
        assertEquals(java.util.Optional.empty(), metrics.latest("echo"));
        assertEquals(0, registry.getMeters().size());
        record(decision);
        org.junit.jupiter.api.Assertions.assertSame(decision, metrics.latest("echo").orElseThrow());
    }

    @Test
    void removingAFunctionTakesItsGaugesWithIt() {
        record(new ScalingDecision(1, 2, 2, 2, 2.0, false));

        metrics.remove("echo");

        assertNull(registry.find("function_scaling_desired_replicas").gauge());
    }
}
