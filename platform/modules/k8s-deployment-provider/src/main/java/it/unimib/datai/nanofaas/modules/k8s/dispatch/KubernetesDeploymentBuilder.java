package it.unimib.datai.nanofaas.modules.k8s.dispatch;

import io.fabric8.kubernetes.api.model.*;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import io.fabric8.kubernetes.api.model.autoscaling.v2.*;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.common.model.ResourceQuantity;
import it.unimib.datai.nanofaas.common.model.ScalingConfig;
import it.unimib.datai.nanofaas.common.model.ScalingStrategy;
import it.unimib.datai.nanofaas.modules.k8s.config.KubernetesProperties;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class KubernetesDeploymentBuilder {
    private static final Set<String> RESERVED_ENV = Set.of(
            "FUNCTION_NAME", "WARM", "TIMEOUT_MS", "EXECUTION_MODE", "WATCHDOG_CMD", "CALLBACK_URL"
    );
    private static final String HANDLER_TIMEOUT_ENV = "NANOFAAS_HANDLER_TIMEOUT";
    private static final String APP_LABEL = "nanofaas";
    private static final String FUNCTION_LABEL = "function";
    private static final int SCALE_TO_ZERO_STABILIZATION_SECONDS = 30;

    private final KubernetesProperties properties;
    private final KubernetesMetricsTranslator metricsTranslator = new KubernetesMetricsTranslator();

    public KubernetesDeploymentBuilder(KubernetesProperties properties) {
        this.properties = properties;
    }

    public static String deploymentName(String functionName) {
        return NanofaasDeploymentConstants.DEPLOYMENT_NAME_PREFIX + functionName;
    }

    public static String serviceName(String functionName) {
        return NanofaasDeploymentConstants.SERVICE_NAME_PREFIX + functionName;
    }

    /** A headless Service has no virtual IP; the control plane picks the pod itself. */
    public static boolean isHeadless(io.fabric8.kubernetes.api.model.Service service) {
        return service.getSpec() != null && "None".equals(service.getSpec().getClusterIP());
    }

    public Deployment buildDeployment(FunctionSpec spec) {
        List<EnvVar> envVars = buildEnvVars(spec);
        ResourceRequirementsBuilder resources = buildResources(spec);
        List<LocalObjectReference> imagePullSecrets = buildImagePullSecrets(spec);
        int replicas = 1;
        if (spec.scalingConfig() != null && spec.scalingConfig().minReplicas() != null) {
            replicas = spec.scalingConfig().minReplicas();
        }
        if (replicas == 0 && hpaOwnsScaling(spec.scalingConfig())) {
            // Kubernetes 1.36 only lets an HPA scale a target up from zero once it
            // has parked that target at zero itself (status condition ScaledToZero).
            // A Deployment created at zero therefore deadlocks: "scaling is disabled
            // since the replica count of the target is zero", forever. Start at one
            // and let the HPA scale it down, which is what stamps that condition.
            replicas = 1;
        }

        Map<String, String> labels = Map.of(
                "app", APP_LABEL,
                FUNCTION_LABEL, spec.name()
        );

        return new DeploymentBuilder()
                .withNewMetadata()
                    .withName(deploymentName(spec.name()))
                    .addToLabels(labels)
                .endMetadata()
                .withNewSpec()
                    .withReplicas(replicas)
                    .withNewSelector()
                        .addToMatchLabels(FUNCTION_LABEL, spec.name())
                    .endSelector()
                    .withNewTemplate()
                        .withNewMetadata()
                            .addToLabels(labels)
                            .addToAnnotations(NanofaasDeploymentConstants.ANNOTATION_SCRAPE, "true")
                            .addToAnnotations(NanofaasDeploymentConstants.ANNOTATION_PATH, "/metrics")
                            .addToAnnotations(NanofaasDeploymentConstants.ANNOTATION_PORT, "8080")
                        .endMetadata()
                        .withNewSpec()
                            .addNewContainer()
                                .withName(FUNCTION_LABEL)
                                .withImage(spec.image())
                                .withImagePullPolicy(properties.imagePullPolicy())
                                .withCommand(spec.command() == null || spec.command().isEmpty() ? null : spec.command())
                                .withEnv(envVars)
                                .withResources(resources.build())
                                .addNewPort()
                                    .withContainerPort(8080)
                                    .withProtocol("TCP")
                                .endPort()
                                .withNewReadinessProbe()
                                    .withNewHttpGet()
                                        .withPath("/health")
                                        .withPort(new IntOrString(8080))
                                    .endHttpGet()
                                    .withInitialDelaySeconds(2)
                                    .withPeriodSeconds(5)
                                .endReadinessProbe()
                            .endContainer()
                            .withImagePullSecrets(imagePullSecrets)
                            .withRestartPolicy("Always")
                        .endSpec()
                    .endTemplate()
                .endSpec()
                .build();
    }

    public io.fabric8.kubernetes.api.model.Service buildService(FunctionSpec spec) {
        return new ServiceBuilder()
                .withNewMetadata()
                    .withName(serviceName(spec.name()))
                    .addToLabels("app", APP_LABEL)
                    .addToLabels(FUNCTION_LABEL, spec.name())
                    .addToAnnotations(NanofaasDeploymentConstants.ANNOTATION_SCRAPE, "true")
                    .addToAnnotations(NanofaasDeploymentConstants.ANNOTATION_PATH, "/metrics")
                    .addToAnnotations(NanofaasDeploymentConstants.ANNOTATION_PORT, "8080")
                .endMetadata()
                .withNewSpec()
                    .withType("ClusterIP")
                    // Headless: no virtual IP, kube-proxy out of the path. The control plane reads
                    // the ready pods from this Service's EndpointSlices and picks one per request.
                    .withClusterIP("None")
                    .addToSelector(FUNCTION_LABEL, spec.name())
                    .addNewPort()
                        .withPort(8080)
                        .withTargetPort(new IntOrString(8080))
                        .withProtocol("TCP")
                    .endPort()
                .endSpec()
                .build();
    }

    static boolean hpaOwnsScaling(ScalingConfig scaling) {
        return scaling != null && scaling.strategy() == ScalingStrategy.HPA;
    }

    public HorizontalPodAutoscaler buildHpa(FunctionSpec spec) {
        ScalingConfig scaling = spec.scalingConfig();
        if (!hpaOwnsScaling(scaling)) {
            return null;
        }

        List<MetricSpec> metricSpecs = metricsTranslator.toMetricSpecs(scaling, spec);

        HorizontalPodAutoscalerBuilder hpa = new HorizontalPodAutoscalerBuilder()
                .withNewMetadata()
                    .withName(deploymentName(spec.name()))
                    .addToLabels("app", APP_LABEL)
                    .addToLabels(FUNCTION_LABEL, spec.name())
                .endMetadata()
                .withNewSpec()
                    .withNewScaleTargetRef()
                        .withApiVersion("apps/v1")
                        .withKind("Deployment")
                        .withName(deploymentName(spec.name()))
                    .endScaleTargetRef()
                    .withMinReplicas(scaling.minReplicas())
                    .withMaxReplicas(scaling.maxReplicas())
                    .withMetrics(metricSpecs)
                .endSpec();

        if (scalesToZero(scaling)) {
            // The HPA's default 5-minute downscale stabilization keeps an idle
            // function at its current size for longer than scale-to-zero is worth.
            // It also has to be the HPA that parks the Deployment at zero, since
            // that is what lets it scale back up from zero later.
            hpa.editSpec()
                    .withNewBehavior()
                        .withNewScaleDown()
                            .withStabilizationWindowSeconds(SCALE_TO_ZERO_STABILIZATION_SECONDS)
                        .endScaleDown()
                    .endBehavior()
                .endSpec();
        }
        return hpa.build();
    }

    private static boolean scalesToZero(ScalingConfig scaling) {
        return hpaOwnsScaling(scaling)
                && scaling.minReplicas() != null
                && scaling.minReplicas() == 0;
    }

    /** The function container's environment, all of it derived from the spec. */
    List<EnvVar> buildEnvVars(FunctionSpec spec) {
        List<EnvVar> envVars = new ArrayList<>();

        envVars.add(new EnvVarBuilder().withName("FUNCTION_NAME").withValue(spec.name()).build());
        envVars.add(new EnvVarBuilder().withName("WARM").withValue("true").build());
        envVars.add(new EnvVarBuilder().withName("TIMEOUT_MS")
                .withValue(String.valueOf(spec.timeoutMs())).build());
        // Every SDK cuts its handler at this deadline, 30 s when unset; the watchdog reads
        // TIMEOUT_MS. A value in the function's own env wins.
        if (spec.timeoutMs() != null && (spec.env() == null || !spec.env().containsKey(HANDLER_TIMEOUT_ENV))) {
            envVars.add(new EnvVarBuilder().withName(HANDLER_TIMEOUT_ENV)
                    .withValue(String.valueOf(spec.timeoutMs())).build());
        }

        if (spec.runtimeMode() != null) {
            envVars.add(new EnvVarBuilder().withName("EXECUTION_MODE")
                    .withValue(spec.runtimeMode().name()).build());
        }

        if (spec.runtimeCommand() != null && !spec.runtimeCommand().isBlank()) {
            envVars.add(new EnvVarBuilder().withName("WATCHDOG_CMD")
                    .withValue(spec.runtimeCommand()).build());
        }

        if (properties.callbackUrl() != null && !properties.callbackUrl().isBlank()) {
            envVars.add(new EnvVarBuilder().withName("CALLBACK_URL")
                    .withValue(properties.callbackUrl()).build());
        }

        if (spec.env() != null) {
            spec.env().forEach((key, value) -> {
                if (!RESERVED_ENV.contains(key)) {
                    envVars.add(new EnvVarBuilder().withName(key).withValue(value).build());
                }
            });
        }

        return envVars;
    }

    private ResourceRequirementsBuilder buildResources(FunctionSpec spec) {
        ResourceRequirementsBuilder resources = new ResourceRequirementsBuilder();
        if (spec.resources() != null) {
            addResources(resources, spec.resources().requests(), true);
            addResources(resources, spec.resources().limits(), false);
        }
        return resources;
    }

    private static void addResources(
            ResourceRequirementsBuilder resources,
            ResourceQuantity quantity,
            boolean request
    ) {
        if (quantity == null) {
            return;
        }
        if (quantity.cpu() != null) {
            Quantity cpu = new Quantity(kubernetesCpu(quantity.cpu()));
            if (request) {
                resources.addToRequests("cpu", cpu);
            } else {
                resources.addToLimits("cpu", cpu);
            }
        }
        if (quantity.memoryMiB() != null) {
            Quantity memory = new Quantity(quantity.memoryMiB() + "Mi");
            if (request) {
                resources.addToRequests("memory", memory);
            } else {
                resources.addToLimits("memory", memory);
            }
        }
    }

    private static String kubernetesCpu(BigDecimal cores) {
        BigDecimal normalized = cores.stripTrailingZeros();
        return normalized.scale() <= 0
                ? normalized.toPlainString()
                : normalized.movePointRight(3).toBigIntegerExact() + "m";
    }

    private List<LocalObjectReference> buildImagePullSecrets(FunctionSpec spec) {
        List<LocalObjectReference> refs = new ArrayList<>();
        if (spec.imagePullSecrets() == null) {
            return refs;
        }
        for (String secretName : spec.imagePullSecrets()) {
            if (secretName != null && !secretName.isBlank()) {
                refs.add(new LocalObjectReference(secretName.trim()));
            }
        }
        return refs;
    }
}
