package it.unimib.datai.nanofaas.modules.concurrencycontrol;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import it.unimib.datai.nanofaas.common.model.ConcurrencyControlMode;
import it.unimib.datai.nanofaas.concurrencycontrolapi.ConcurrencyTargets;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Publishes what the concurrency controller decided: the per-replica target it is aiming at, and
 * which mode produced it.
 *
 * <p>Registration happens on the first {@link #update} for a function rather than through a
 * separate priming call. A priming call is a call somebody has to remember to make, and the one
 * this class used to have was left behind by a refactor: the gauges stopped reaching the registry
 * while every controller kept reporting into it.
 */
final class ConcurrencyControlMetrics implements ConcurrencyTargets {
    private final MeterRegistry registry;
    private final Map<String, Values> byFunction = new ConcurrentHashMap<>();

    ConcurrencyControlMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    /** Record a decision, registering the function's gauges on first sight. */
    void update(String functionName, ConcurrencyControlMode mode, int limit) {
        var decision = new Decision(mode, Math.max(0, limit));
        Values values = byFunction.computeIfAbsent(functionName, name -> register(name, decision));
        values.decision().set(decision);
    }

    @Override
    public OptionalInt targetInFlightPerPod(String functionName) {
        Values values = byFunction.get(functionName);
        if (values == null) {
            return OptionalInt.empty();
        }
        Decision decision = values.decision().get();
        return switch (decision.mode()) {
            case BUDGETED, SOJOURN -> OptionalInt.empty();
            case FIXED, STATIC_PER_POD, ADAPTIVE_PER_POD -> OptionalInt.of(decision.limit());
        };
    }

    void remove(String functionName) {
        Values values = byFunction.remove(functionName);
        if (values != null) {
            values.meterIds().forEach(registry::remove);
        }
    }

    private Values register(String functionName, Decision initial) {
        List<Meter.Id> ids = new ArrayList<>();
        var decision = new AtomicReference<>(initial);
        ids.add(Gauge.builder("function_target_inflight_per_pod", decision, current -> current.get().limit())
                .tag("function", functionName)
                .register(registry).getId());

        for (ConcurrencyControlMode candidate : ConcurrencyControlMode.values()) {
            ids.add(Gauge.builder("function_concurrency_controller_mode", decision,
                            current -> current.get().mode() == candidate ? 1 : 0)
                    .tag("function", functionName)
                    .tag("mode", candidate.name())
                    .register(registry).getId());
        }
        return new Values(decision, ids);
    }

    private record Decision(ConcurrencyControlMode mode, int limit) { }

    private record Values(AtomicReference<Decision> decision, List<Meter.Id> meterIds) { }
}
