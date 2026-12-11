package it.unimib.datai.nanofaas.modules.k8s.imagevalidation;

import io.fabric8.kubernetes.api.model.ContainerState;
import io.fabric8.kubernetes.api.model.ContainerStateWaiting;
import io.fabric8.kubernetes.api.model.LocalObjectReference;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import it.unimib.datai.nanofaas.common.model.ExecutionMode;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.modules.k8s.config.KubernetesProperties;
import it.unimib.datai.nanofaas.deploymentproviderapi.ImageValidationException;
import it.unimib.datai.nanofaas.deploymentproviderapi.ImageValidator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

public class KubernetesImageValidator implements ImageValidator {
    /** Annotation naming the validation run that created a Pod, for cleanup after an unknown create outcome. */
    static final String VALIDATION_ID = "nanofaas.io/image-validation-id";

    private static final Logger log = LoggerFactory.getLogger(KubernetesImageValidator.class);
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(20);
    private static final Duration DEFAULT_POLL_INTERVAL = Duration.ofMillis(500);

    private final ObjectProvider<KubernetesClient> clientProvider;
    private final KubernetesProperties properties;
    private final Duration timeout;
    private final Duration pollInterval;

    public KubernetesImageValidator(ObjectProvider<KubernetesClient> clientProvider, KubernetesProperties properties) {
        this(clientProvider, properties, DEFAULT_TIMEOUT, DEFAULT_POLL_INTERVAL);
    }

    KubernetesImageValidator(ObjectProvider<KubernetesClient> clientProvider,
                             KubernetesProperties properties,
                             Duration timeout,
                             Duration pollInterval) {
        this.clientProvider = clientProvider;
        this.properties = properties;
        this.timeout = timeout;
        this.pollInterval = pollInterval;
    }

    @Override
    public void validate(FunctionSpec spec) {
        if (spec.executionMode() != ExecutionMode.DEPLOYMENT) {
            return;
        }
        KubernetesClient client;
        try {
            client = clientProvider.getObject();
        } catch (Exception _) {
            throw ImageValidationException.registryUnavailable(spec.image(), "Kubernetes client unavailable");
        }

        String namespace = resolveNamespace(client);
        String podName = validationPodName(spec.name());
        Pod pod = buildValidationPod(spec, podName);
        String validationId = java.util.UUID.randomUUID().toString();
        pod.getMetadata().getAnnotations().put(VALIDATION_ID, validationId);

        Pod created;
        try {
            created = client.pods().inNamespace(namespace).resource(pod).create();
        } catch (RuntimeException rejected) {
            // A 4xx is a definite refusal (409 AlreadyExists among them): nothing was created, and
            // whatever Pod has that name is not this validation's. Otherwise the outcome is unknown,
            // and only a Pod carrying this validation's id is ours to remove (#319).
            boolean definite = rejected instanceof KubernetesClientException api && api.getCode() >= 400 && api.getCode() < 500;
            if (!definite) {
                deleteOwned(client, namespace, podName,
                        candidate -> validationId.equals(candidate.getMetadata().getAnnotations().get(VALIDATION_ID)));
            }
            throw rejected;
        }
        String uid = created == null || created.getMetadata() == null ? null : created.getMetadata().getUid();
        try {
            waitForImagePullResult(client, namespace, podName, spec.image());
        } finally {
            // The UID the API assigned: a replacement created under the same name is not deleted.
            deleteOwned(client, namespace, podName, candidate -> uid != null && uid.equals(candidate.getMetadata().getUid()));
        }
    }

    // ponytail: get-then-delete leaves a window for a replacement between the two; a UID
    // precondition on the delete closes it if a same-named Pod in that window ever matters.
    private void deleteOwned(KubernetesClient client, String namespace, String podName,
                             java.util.function.Predicate<Pod> ours) {
        try {
            Pod current = client.pods().inNamespace(namespace).withName(podName).get();
            if (current != null && current.getMetadata() != null && ours.test(current)) {
                client.pods().inNamespace(namespace).withName(podName).delete();
            }
        } catch (Exception cleanupFailure) {
            log.warn("Failed to delete image validation pod {}/{}", namespace, podName, cleanupFailure);
        }
    }

    private void waitForImagePullResult(KubernetesClient client, String namespace, String podName, String image) {
        long deadlineNs = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadlineNs) {
            Pod pod = client.pods().inNamespace(namespace).withName(podName).get();
            if (pod != null && pod.getStatus() != null) {
                if (isImagePulled(pod)) {
                    return;
                }

                ImageValidationException pullError = extractPullError(pod, image);
                if (pullError != null) {
                    throw pullError;
                }
            }

            try {
                Thread.sleep(pollInterval.toMillis());
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                throw ImageValidationException.registryUnavailable(image, "Interrupted while validating image");
            }
        }

        throw ImageValidationException.registryUnavailable(image, "Timed out waiting for image pull");
    }

    private boolean isImagePulled(Pod pod) {
        String phase = pod.getStatus().getPhase();
        if ("Running".equalsIgnoreCase(phase) || "Succeeded".equalsIgnoreCase(phase)) {
            return true;
        }
        if (pod.getStatus().getContainerStatuses() == null) {
            return false;
        }
        return pod.getStatus().getContainerStatuses().stream()
                .map(cs -> cs.getState())
                .filter(Objects::nonNull)
                .anyMatch(state -> state.getRunning() != null || state.getTerminated() != null);
    }

    private ImageValidationException extractPullError(Pod pod, String image) {
        if (pod.getStatus().getContainerStatuses() == null) {
            return null;
        }
        for (var status : pod.getStatus().getContainerStatuses()) {
            ContainerState state = status.getState();
            if (state == null || state.getWaiting() == null) {
                continue;
            }
            ImageValidationException error = pullErrorFor(state.getWaiting(), image);
            if (error != null) {
                return error;
            }
        }
        return null;
    }

    private ImageValidationException pullErrorFor(ContainerStateWaiting waiting, String image) {
        String reason = waiting.getReason() == null ? "" : waiting.getReason();
        String message = waiting.getMessage() == null ? "" : waiting.getMessage();
        String lowerReason = reason.toLowerCase(Locale.ROOT);
        String lowerMessage = message.toLowerCase(Locale.ROOT);

        if (isImageNotFound(lowerReason, lowerMessage)) {
            return ImageValidationException.notFound(image);
        }
        if (isAuthFailure(lowerMessage)) {
            return ImageValidationException.authRequired(image);
        }
        if ("errimagepull".equals(lowerReason) || "imagepullbackoff".equals(lowerReason)) {
            return ImageValidationException.registryUnavailable(image, reason + ": " + message);
        }
        return null;
    }

    private static boolean isImageNotFound(String reason, String message) {
        return message.contains("not found")
                || message.contains("manifest unknown")
                || message.contains("name unknown")
                || "invalidimagename".equals(reason)
                // pullPolicy Never with the image absent from the node: it will never appear.
                || "errimageneverpull".equals(reason);
    }

    private static boolean isAuthFailure(String message) {
        return message.contains("pull access denied")
                || message.contains("authentication required")
                || message.contains("unauthorized")
                || message.contains("denied");
    }

    private Pod buildValidationPod(FunctionSpec spec, String podName) {
        List<LocalObjectReference> imagePullSecrets = new ArrayList<>();
        if (spec.imagePullSecrets() != null) {
            for (String secret : spec.imagePullSecrets()) {
                if (secret != null && !secret.isBlank()) {
                    imagePullSecrets.add(new LocalObjectReference(secret.trim()));
                }
            }
        }

        return new PodBuilder()
                .withNewMetadata()
                    .withName(podName)
                    .addToLabels("app", "nanofaas")
                    .addToLabels("nanofaas.io/purpose", "image-validation")
                    .addToLabels("nanofaas.io/function", spec.name())
                    .withAnnotations(new java.util.HashMap<>())
                .endMetadata()
                .withNewSpec()
                    .addNewContainer()
                        .withName("validate")
                        .withImage(spec.image())
                        // Pull as the function Deployment will, or node-loaded images fail validation.
                        .withImagePullPolicy(properties.imagePullPolicy())
                    .endContainer()
                    .withImagePullSecrets(imagePullSecrets)
                    .withRestartPolicy("Never")
                    .withTerminationGracePeriodSeconds(0L)
                .endSpec()
                .build();
    }

    private String resolveNamespace(KubernetesClient client) {
        if (properties.namespace() != null && !properties.namespace().isBlank()) {
            return properties.namespace();
        }
        if (client.getNamespace() != null && !client.getNamespace().isBlank()) {
            return client.getNamespace();
        }
        return "default";
    }

    private static String validationPodName(String functionName) {
        String normalized = functionName == null ? "fn" : functionName.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9-]+", "-")
                .replaceAll("-{2,}+", "-");
        normalized = stripTrailingDashes(normalized.replaceAll("^(?>-+)", ""));
        if (normalized.isBlank()) {
            normalized = "fn";
        }
        String suffix = Long.toString(System.nanoTime(), 36);
        String base = "imgval-" + normalized;
        int maxBase = 63 - 1 - suffix.length();
        if (base.length() > maxBase) {
            base = stripTrailingDashes(base.substring(0, maxBase));
        }
        return base + "-" + suffix;
    }

    private static String stripTrailingDashes(String s) {
        int end = s.length();
        while (end > 0 && s.charAt(end - 1) == '-') {
            end--;
        }
        return s.substring(0, end);
    }

}
