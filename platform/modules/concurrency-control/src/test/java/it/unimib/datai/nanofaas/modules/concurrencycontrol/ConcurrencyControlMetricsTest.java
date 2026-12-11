package it.unimib.datai.nanofaas.modules.concurrencycontrol;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import it.unimib.datai.nanofaas.common.model.ConcurrencyControlMode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.OptionalInt;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ConcurrencyControlMetricsTest {
    @Test
    void targetPreservesZeroAndFollowsTheFunctionLifecycle() {
        var registry = new SimpleMeterRegistry();
        var metrics = new ConcurrencyControlMetrics(registry);
        assertEquals(OptionalInt.empty(), metrics.targetInFlightPerPod("echo"));
        assertEquals(0, registry.getMeters().size());
        var mode = ConcurrencyControlMode.values()[0];
        metrics.update("echo", mode, 0);
        assertEquals(OptionalInt.of(0), metrics.targetInFlightPerPod("echo"));
        metrics.update("echo", mode, 3);
        assertEquals(OptionalInt.of(3), metrics.targetInFlightPerPod("echo"));
        metrics.remove("echo");
        assertEquals(OptionalInt.empty(), metrics.targetInFlightPerPod("echo"));
        assertEquals(0, registry.getMeters().size());
    }

    @ParameterizedTest
    @EnumSource(value = ConcurrencyControlMode.class, names = {"BUDGETED", "SOJOURN"})
    void functionWideDecisionsClearThePerPodTargetAndKeepTheExistingGauges(ConcurrencyControlMode mode) {
        var registry = new SimpleMeterRegistry();
        var metrics = new ConcurrencyControlMetrics(registry);
        metrics.update("echo", ConcurrencyControlMode.STATIC_PER_POD, 3);
        assertEquals(OptionalInt.of(3), metrics.targetInFlightPerPod("echo"));

        metrics.update("echo", mode, 12);
        assertEquals(OptionalInt.empty(), metrics.targetInFlightPerPod("echo"));
        assertEquals(12.0, registry.get("function_target_inflight_per_pod").tag("function", "echo").gauge().value());
        assertEquals(1.0, registry.get("function_concurrency_controller_mode").tags("function", "echo", "mode", mode.name()).gauge().value());
        assertEquals(0.0, registry.get("function_concurrency_controller_mode").tags("function", "echo", "mode", "STATIC_PER_POD").gauge().value());

        metrics.update("echo", ConcurrencyControlMode.ADAPTIVE_PER_POD, 2);
        assertEquals(OptionalInt.of(2), metrics.targetInFlightPerPod("echo"));
    }
}
