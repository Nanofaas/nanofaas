package it.unimib.datai.nanofaas.modules.autoscaler;

import it.unimib.datai.nanofaas.autoscalerapi.ScalingDecision;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.common.model.ScalingConfig;
import it.unimib.datai.nanofaas.common.model.ScalingMetric;

public final class ScalingDecisionCalculator {
    private static final double DEFAULT_TARGET = 50.0;

    private final ScalingMetricsReader metricsReader;

    public ScalingDecisionCalculator(ScalingMetricsReader metricsReader) {
        this.metricsReader = metricsReader;
    }

    public ScalingDecision calculate(FunctionSpec spec, int currentReplicas) {
        ScalingConfig scaling = spec.scalingConfig();
        int normalizedCurrentReplicas = currentReplicas <= 0
                ? Math.max(1, scaling.minReplicas())
                : currentReplicas;

        double maxRatio = 0.0;
        if (scaling.metrics() != null) {
            // One observation per metric and evaluation: reading rps advances its dispatch sample, so a
            // second target of the same metric read again saw a zero delta, and the decision depended
            // on the order of the targets (#321).
            java.util.Map<java.util.List<String>, Double> observed = new java.util.HashMap<>();
            for (ScalingMetric metric : scaling.metrics()) {
                double currentValue = observed.computeIfAbsent(
                        java.util.Arrays.asList(metric.type(), metric.query()),
                        _ -> metricsReader.readMetric(spec.name(), metric));
                double targetValue = parseTarget(metric.target());
                if (targetValue > 0) {
                    maxRatio = Math.max(maxRatio, currentValue / targetValue);
                }
            }
        }

        // Kept apart on purpose: the clamp used to overwrite the recommendation in
        // place, so a decision pinned at maxReplicas was indistinguishable from a
        // metric that had stopped rising.
        int recommendedReplicas = (int) Math.ceil(maxRatio * normalizedCurrentReplicas);
        int desiredReplicas =
                Math.clamp(recommendedReplicas, scaling.minReplicas(), scaling.maxReplicas());

        int effectiveReplicas = currentReplicas <= 0
                ? Math.max(1, scaling.minReplicas())
                : normalizedCurrentReplicas;

        return new ScalingDecision(
                normalizedCurrentReplicas,
                recommendedReplicas,
                desiredReplicas,
                effectiveReplicas,
                maxRatio,
                desiredReplicas < normalizedCurrentReplicas
        );
    }

    private double parseTarget(String target) {
        try {
            if (target == null || target.isBlank()) {
                return DEFAULT_TARGET;
            }
            return Double.parseDouble(target);
        } catch (RuntimeException _) {
            return DEFAULT_TARGET;
        }
    }
}
