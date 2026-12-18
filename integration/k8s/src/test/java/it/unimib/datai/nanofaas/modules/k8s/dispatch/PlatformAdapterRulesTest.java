package it.unimib.datai.nanofaas.modules.k8s.dispatch;

import io.fabric8.kubernetes.api.model.autoscaling.v2.MetricSpec;
import it.unimib.datai.nanofaas.common.model.ExecutionMode;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.common.model.RuntimeMode;
import it.unimib.datai.nanofaas.common.model.ScalingConfig;
import it.unimib.datai.nanofaas.common.model.ScalingMetric;
import it.unimib.datai.nanofaas.common.model.ScalingStrategy;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.FileSystemResource;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Verify the actual provider's metric names against the platform chart. */
class PlatformAdapterRulesTest {
    private final KubernetesMetricsTranslator translator = new KubernetesMetricsTranslator();

    @Test
    void everySupportedScalingMetricHasAnExternalAdapterRule() {
        var values = new YamlPropertiesFactoryBean();
        values.setResources(new FileSystemResource(System.getProperty("platform.chartValues")));
        var properties = values.getObject();
        Set<String> rules = properties.stringPropertyNames().stream()
                .filter(key -> key.matches("hpa-metrics-adapter\\.rules\\.external\\[[0-9]+]\\.name\\.as"))
                .map(properties::getProperty)
                .collect(Collectors.toSet());

        for (String type : List.of("queue_depth", "in_flight", "rps")) {
            String name = externalMetricName(type);
            assertTrue(rules.contains(name), () -> "Missing Helm adapter rule for " + name);
        }
    }

    private String externalMetricName(String type) {
        ScalingConfig config = new ScalingConfig(ScalingStrategy.HPA, 1, 10,
                List.of(new ScalingMetric(type, "5", null)));
        List<MetricSpec> specs = translator.toMetricSpecs(config, functionSpec());
        assertEquals(1, specs.size(), "translator produced no MetricSpec for type " + type);
        return specs.get(0).getExternal().getMetric().getName();
    }

    private FunctionSpec functionSpec() {
        return new FunctionSpec(
                "echo", "nanofaas/java-warm-echo:0.5.0",
                List.of(), Map.of(),
                null, 30000, 4, 100, 3,
                null, ExecutionMode.DEPLOYMENT, RuntimeMode.HTTP, null, null
        );
    }
}
