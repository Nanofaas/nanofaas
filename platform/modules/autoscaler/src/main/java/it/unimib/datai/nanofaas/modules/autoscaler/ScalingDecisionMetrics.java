package it.unimib.datai.nanofaas.modules.autoscaler;

import it.unimib.datai.nanofaas.autoscalerapi.ScalingDecision;
import it.unimib.datai.nanofaas.autoscalerapi.ScalingDecisions;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.ToDoubleFunction;

/**
 * Publishes what the internal autoscaler decided, so a run can be explained afterwards.
 *
 * <p>The replica counts a run records say where the deployment ended up; they say nothing
 * about why. For the Kubernetes HPA path that gap is filled by kube-state-metrics, which
 * republishes the HPA object's status. The internal scaler has no such object, so a run
 * driven by it had no record of its reasoning at all — and diagnosing one meant inferring
 * decisions from replica counts after the fact.
 *
 * <p>Unlike the HPA, this can publish the recommendation <em>before</em> the clamp:
 * Kubernetes reports only the clamped value, so "it wanted 6" and "it wanted 40" look
 * identical there. Here they do not.
 */
public class ScalingDecisionMetrics implements ScalingDecisions {

    private final MeterRegistry registry;
    private final Map<String, Registration> byFunction = new ConcurrentHashMap<>();

    public ScalingDecisionMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    void register(String functionName) {
        byFunction.computeIfAbsent(functionName, Registration::new);
    }

    Registration registration(String functionName) {
        return byFunction.get(functionName);
    }

    /** Publishes only to the same registration that owned the scaling observation. */
    void recordDecision(Registration observed, ScalingDecision decision) {
        byFunction.computeIfPresent(observed.functionName, (name, current) -> {
            if (current == observed) {
                current.decision.set(decision);
                if (current.meterIds.isEmpty()) {
                    current.meterIds = registerMeters(name, current.decision);
                }
            }
            return current;
        });
    }

    @Override
    public Optional<ScalingDecision> latest(String functionName) {
        Registration current = byFunction.get(functionName);
        return current == null ? Optional.empty() : Optional.ofNullable(current.decision.get());
    }

    public void remove(String functionName) {
        byFunction.computeIfPresent(functionName, (name, current) -> {
            current.meterIds.forEach(registry::remove);
            return null;
        });
    }

    private List<Meter.Id> registerMeters(String functionName, AtomicReference<ScalingDecision> decision) {
        return List.of(
                gauge("function_scaling_recommended_replicas", decision, functionName, ScalingDecision::recommendedReplicas),
                gauge("function_scaling_desired_replicas", decision, functionName, ScalingDecision::desiredReplicas),
                gauge("function_scaling_limited", decision, functionName, value -> value.limited() ? 1 : 0),
                gauge("function_scaling_ratio_milli", decision, functionName,
                        value -> Math.round(value.maxRatio() * 1000)));
    }

    private Meter.Id gauge(String name, AtomicReference<ScalingDecision> decision, String functionName,
                           ToDoubleFunction<ScalingDecision> read) {
        return Gauge.builder(name, decision, ref -> read.applyAsDouble(ref.get()))
                .tag("function", functionName)
                .register(registry)
                .getId();
    }

    static final class Registration {
        private final String functionName;
        private final AtomicReference<ScalingDecision> decision = new AtomicReference<>();
        // Registration and removal serialize on the function's map entry.
        private List<Meter.Id> meterIds = List.of();

        private Registration(String functionName) {
            this.functionName = functionName;
        }
    }
}
