package it.unimib.datai.nanofaas.modules.concurrencycontrol;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import it.unimib.datai.nanofaas.common.model.ConcurrencyControlMode;
import org.junit.jupiter.api.Test;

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
}
