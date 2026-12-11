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
    private final Map<String, Values> byFunction = new ConcurrentHashMap<>();

    public ScalingDecisionMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    /** Record a decision, registering the function's gauges on first sight. */
    public void recordDecision(String functionName, ScalingDecision decision) {
        byFunction.compute(functionName, (name, values) -> {
            if (values == null) {
                return register(name, decision);
            }
            values.decision().set(decision);
            return values;
        });
    }

    @Override
    public Optional<ScalingDecision> latest(String functionName) {
        Values values = byFunction.get(functionName);
        return values == null ? Optional.empty() : Optional.of(values.decision().get());
    }

    public void remove(String functionName) {
        byFunction.computeIfPresent(functionName, (name, values) -> {
            values.meterIds().forEach(registry::remove);
            return null;
        });
    }

    private Values register(String functionName, ScalingDecision initial) {
        var decision = new AtomicReference<>(initial);
        List<Meter.Id> ids = List.of(
                gauge("function_scaling_recommended_replicas", decision, functionName, ScalingDecision::recommendedReplicas),
                gauge("function_scaling_desired_replicas", decision, functionName, ScalingDecision::desiredReplicas),
                gauge("function_scaling_limited", decision, functionName, value -> value.limited() ? 1 : 0),
                gauge("function_scaling_ratio_milli", decision, functionName,
                        value -> Math.round(value.maxRatio() * 1000)));
        return new Values(decision, ids);
    }

    private Meter.Id gauge(String name, AtomicReference<ScalingDecision> decision, String functionName,
                           ToDoubleFunction<ScalingDecision> read) {
        return Gauge.builder(name, decision, ref -> read.applyAsDouble(ref.get()))
                .tag("function", functionName)
                .register(registry)
                .getId();
    }

    private record Values(AtomicReference<ScalingDecision> decision, List<Meter.Id> meterIds) {}
}
