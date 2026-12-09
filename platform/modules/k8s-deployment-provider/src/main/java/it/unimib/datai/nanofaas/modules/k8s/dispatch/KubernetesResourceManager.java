package it.unimib.datai.nanofaas.modules.k8s.dispatch;

import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.EnvVar;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.autoscaling.v2.HorizontalPodAutoscaler;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.base.PatchContext;
import io.fabric8.kubernetes.client.dsl.base.PatchType;
import io.fabric8.kubernetes.client.utils.Serialization;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.controlplane.deployment.PartialDeprovisionException;
import it.unimib.datai.nanofaas.controlplane.deployment.ProvisionResult;
import it.unimib.datai.nanofaas.controlplane.deployment.ReplicaStatus;
import it.unimib.datai.nanofaas.modules.k8s.config.KubernetesProperties;
import it.unimib.datai.nanofaas.modules.k8s.deployment.KubernetesManagedDeploymentProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@Component
public class KubernetesResourceManager {
    private static final Logger log = LoggerFactory.getLogger(KubernetesResourceManager.class);

    private final ObjectProvider<KubernetesClient> clientProvider;
    private final KubernetesDeploymentBuilder builder;
    private final String resolvedNamespace;

    public KubernetesResourceManager(ObjectProvider<KubernetesClient> clientProvider, KubernetesProperties properties) {
        this.clientProvider = clientProvider;
        this.builder = new KubernetesDeploymentBuilder(properties);
        this.resolvedNamespace = resolveNamespace(properties);
    }

    /**
     * Creates Deployment + headless Service (+ HPA if strategy=HPA) for a function.
     * Existing objects are patched in place, preserving deployment history across
     * updates; the one exception is a Service that is not headless, which is
     * deleted and created again because its clusterIP cannot be changed.
     */
    public void provision(FunctionSpec spec) {
        Deployment deployment = builder.buildDeployment(spec);
        Service service = builder.buildService(spec);
        KubernetesClient client = clientProvider.getObject();
        boolean deploymentCreated = false;
        boolean serviceCreated = false;
        boolean hpaCreated = false;

        try {
            deploymentCreated = createOrPatchDeployment(client, deployment);
            log.info("Created/updated Deployment {} for function {}", deployment.getMetadata().getName(), spec.name());

            serviceCreated = createOrPatchService(client, service);
            log.info("Created/updated Service {} for function {}", service.getMetadata().getName(), spec.name());

            if (isHpaManaged(spec)) {
                HorizontalPodAutoscaler hpa = builder.buildHpa(spec);
                if (hpa != null) {
                    hpaCreated = createOrPatchHpa(client, hpa);
                    log.info("Created/updated HPA {} for function {}", hpa.getMetadata().getName(), spec.name());
                }
            } else {
                client.autoscaling().v2().horizontalPodAutoscalers()
                        .inNamespace(resolvedNamespace)
                        .withName(KubernetesDeploymentBuilder.deploymentName(spec.name()))
                        .delete();
            }
        } catch (RuntimeException failure) {
            String deploymentName = KubernetesDeploymentBuilder.deploymentName(spec.name());
            rollbackOnFailure(client, deploymentName, KubernetesDeploymentBuilder.serviceName(spec.name()),
                    deploymentCreated, serviceCreated, hpaCreated, failure);
            throw failure;
        }

        log.info("Function {} provisioned in namespace {}", spec.name(), resolvedNamespace);
    }

    /**
     * Restores a function's resources at their persisted names without destroying
     * anything healthy: the existing Deployment and a headless Service are left alone,
     * only the missing pieces are created, and a non-HPA Deployment is scaled to the
     * coordinator-driven replica target. A Service that is not headless (created by an
     * earlier version) is recreated, since its clusterIP cannot be changed in place.
     * HPA config is restored but its replica count is left to Kubernetes.
     */
    public ProvisionResult reconcile(FunctionSpec spec,
                                     int desiredReplicas,
                                     Map<String, String> deploymentObjects) {
        ResourceNames names = requirePersistedNames(spec.name(), deploymentObjects);
        KubernetesClient client = clientProvider.getObject();

        Deployment existingDeployment = client.apps().deployments()
                .inNamespace(names.namespace()).withName(names.deployment()).get();
        Service existingService = client.services()
                .inNamespace(names.namespace()).withName(names.service()).get();

        if (existingDeployment == null) {
            createDeployment(client, spec, names, desiredReplicas);
        } else {
            // The recovered spec is the durable one: a PATCH persisted before its rollout failed
            // must still reach the pods (#361). Unchanged environments write nothing.
            rollOutEnvironment(client.apps().deployments().inNamespace(names.namespace()).withName(names.deployment()),
                    existingDeployment, spec);
            if (!isHpaManaged(spec)
                    && !Objects.equals(existingDeployment.getSpec().getReplicas(), desiredReplicas)) {
                client.apps().deployments().inNamespace(names.namespace())
                        .withName(names.deployment()).scale(desiredReplicas);
            }
        }
        if (existingService == null) {
            createService(client, spec, names);
        } else if (!KubernetesDeploymentBuilder.isHeadless(existingService)) {
            deleteService(client, names.namespace(), names.service());
            createService(client, spec, names);
        }
        if (isHpaManaged(spec)) {
            if (getHpa(client, names) == null) {
                createHpa(client, spec, names);
            }
        } else if (getHpa(client, names) != null) {
            client.autoscaling().v2().horizontalPodAutoscalers()
                    .inNamespace(names.namespace()).withName(names.deployment()).delete();
        }

        return provisionResult(names);
    }

    /**
     * Rejects persisted deployment objects that name other resources than {@link #deprovision}
     * would delete, such as the same names in another namespace (#308). An empty map is a record
     * from before the objects were persisted and passes.
     */
    public void verifyDeploymentObjects(String functionName, Map<String, String> deploymentObjects) {
        if (!deploymentObjects.isEmpty()) {
            requirePersistedNames(functionName, deploymentObjects);
        }
    }

    private ResourceNames requirePersistedNames(String functionName, Map<String, String> deploymentObjects) {
        String namespace = deploymentObjects.get(ProvisionResult.NAMESPACE);
        String deployment = deploymentObjects.get(ProvisionResult.DEPLOYMENT);
        String service = deploymentObjects.get(ProvisionResult.SERVICE);
        if (namespace == null || namespace.isBlank()
                || deployment == null || deployment.isBlank()
                || service == null || service.isBlank()) {
            throw new IllegalArgumentException("Persisted deployment objects are missing required names");
        }
        String expectedDeployment = KubernetesDeploymentBuilder.deploymentName(functionName);
        String expectedService = KubernetesDeploymentBuilder.serviceName(functionName);
        if (!namespace.equals(resolvedNamespace)) {
            throw new IllegalArgumentException("Function '" + functionName + "' was deployed in namespace '"
                    + namespace + "', but this control plane manages namespace '" + resolvedNamespace
                    + "'; configure that namespace to recover or remove it");
        }
        if (!deployment.equals(expectedDeployment) || !service.equals(expectedService)) {
            throw new IllegalArgumentException(
                    "Persisted deployment object names do not match function '" + functionName + "'");
        }
        return new ResourceNames(namespace, deployment, service);
    }

    private void createDeployment(KubernetesClient client, FunctionSpec spec, ResourceNames names, int desiredReplicas) {
        Deployment deployment = builder.buildDeployment(spec);
        if (!isHpaManaged(spec)) {
            deployment.getSpec().setReplicas(desiredReplicas);
        }
        client.apps().deployments().inNamespace(names.namespace()).resource(deployment).create();
    }

    private void createService(KubernetesClient client, FunctionSpec spec, ResourceNames names) {
        Service service = builder.buildService(spec);
        client.services().inNamespace(names.namespace()).resource(service).create();
    }

    private HorizontalPodAutoscaler getHpa(KubernetesClient client, ResourceNames names) {
        return client.autoscaling().v2().horizontalPodAutoscalers()
                .inNamespace(names.namespace()).withName(names.deployment()).get();
    }

    private void createHpa(KubernetesClient client, FunctionSpec spec, ResourceNames names) {
        HorizontalPodAutoscaler hpa = builder.buildHpa(spec);
        if (hpa != null) {
            client.autoscaling().v2().horizontalPodAutoscalers()
                    .inNamespace(names.namespace()).resource(hpa).create();
        }
    }

    private static boolean isHpaManaged(FunctionSpec spec) {
        return KubernetesDeploymentBuilder.hpaOwnsScaling(spec.scalingConfig());
    }

    private ProvisionResult provisionResult(ResourceNames names) {
        // No endpoint URL: the control plane picks the pod of every invocation itself.
        return new ProvisionResult(null,
                KubernetesManagedDeploymentProvider.BACKEND_ID, Map.of(
                ProvisionResult.DEPLOYMENT, names.deployment(),
                ProvisionResult.SERVICE, names.service(),
                ProvisionResult.NAMESPACE, names.namespace()));
    }

    private record ResourceNames(String namespace, String deployment, String service) {}

    private boolean createOrPatchDeployment(KubernetesClient client, Deployment deployment) {
        var deploymentResource = client.apps().deployments()
                .inNamespace(resolvedNamespace)
                .withName(deployment.getMetadata().getName());
        if (deploymentResource.get() == null) {
            client.apps().deployments()
                    .inNamespace(resolvedNamespace)
                    .resource(deployment)
                    .create();
            return true;
        }
        deploymentResource.patch(PatchContext.of(PatchType.JSON_MERGE), Serialization.asJson(deployment));
        return false;
    }

    private boolean createOrPatchService(KubernetesClient client, Service service) {
        var serviceResource = client.services()
                .inNamespace(resolvedNamespace)
                .withName(service.getMetadata().getName());
        Service existing = serviceResource.get();
        if (existing != null && !KubernetesDeploymentBuilder.isHeadless(existing)) {
            // clusterIP is immutable: a ClusterIP Service only becomes headless by being recreated.
            deleteService(client, resolvedNamespace, service.getMetadata().getName());
            existing = null;
        }
        if (existing == null) {
            client.services()
                    .inNamespace(resolvedNamespace)
                    .resource(service)
                    .create();
            return true;
        }
        serviceResource.patch(PatchContext.of(PatchType.JSON_MERGE), Serialization.asJson(service));
        return false;
    }

    private static void deleteService(KubernetesClient client, String namespace, String name) {
        var resource = client.services().inNamespace(namespace).withName(name);
        resource.delete();
        // Creating the same name while the old object is still being removed is a conflict.
        resource.waitUntilCondition(java.util.Objects::isNull, 30, java.util.concurrent.TimeUnit.SECONDS);
    }

    private boolean createOrPatchHpa(KubernetesClient client, HorizontalPodAutoscaler hpa) {
        var hpaResource = client.autoscaling().v2().horizontalPodAutoscalers()
                .inNamespace(resolvedNamespace)
                .withName(hpa.getMetadata().getName());
        if (hpaResource.get() == null) {
            client.autoscaling().v2().horizontalPodAutoscalers()
                    .inNamespace(resolvedNamespace)
                    .resource(hpa)
                    .create();
            return true;
        }
        hpaResource.patch(PatchContext.of(PatchType.JSON_MERGE), Serialization.asJson(hpa));
        return false;
    }

    private void rollbackOnFailure(KubernetesClient client, String deploymentName, String serviceName,
                                   boolean deploymentCreated, boolean serviceCreated, boolean hpaCreated,
                                   RuntimeException failure) {
        if (hpaCreated) {
            suppressCleanupFailure(failure, () -> client.autoscaling().v2().horizontalPodAutoscalers()
                    .inNamespace(resolvedNamespace).withName(deploymentName).delete());
        }
        if (serviceCreated) {
            suppressCleanupFailure(failure, () -> client.services().inNamespace(resolvedNamespace)
                    .withName(serviceName).delete());
        }
        if (deploymentCreated) {
            suppressCleanupFailure(failure, () -> client.apps().deployments().inNamespace(resolvedNamespace)
                    .withName(deploymentName).delete());
        }
    }

    private static void suppressCleanupFailure(RuntimeException provisioningFailure, Runnable cleanup) {
        try {
            cleanup.run();
        } catch (RuntimeException cleanupFailure) {
            provisioningFailure.addSuppressed(cleanupFailure);
        }
    }

    /**
     * Deletes Deployment, Service, and HPA (if exists) for a function.
     */
    public void deprovision(String functionName) {
        String name = KubernetesDeploymentBuilder.deploymentName(functionName);
        String service = KubernetesDeploymentBuilder.serviceName(functionName);
        KubernetesClient client = clientProvider.getObject();
        // Every delete is attempted (#298). Once one succeeded, a failure is partial: the function
        // lost a resource, so it must stay in pending removal rather than be restored.
        List<RuntimeException> failures = new ArrayList<>();
        List<String> remaining = new ArrayList<>();
        int deleted = 0;
        Map<String, Runnable> deletes = new LinkedHashMap<>();
        deletes.put("hpa/" + name, () -> client.autoscaling().v2().horizontalPodAutoscalers()
                .inNamespace(resolvedNamespace).withName(name).delete());
        deletes.put("service/" + service, () -> client.services()
                .inNamespace(resolvedNamespace).withName(service).delete());
        deletes.put("deployment/" + name, () -> client.apps().deployments()
                .inNamespace(resolvedNamespace).withName(name).delete());
        for (var delete : deletes.entrySet()) {
            try {
                delete.getValue().run();
                deleted++;
            } catch (RuntimeException failure) {
                failures.add(failure);
                remaining.add(delete.getKey());
            }
        }
        if (failures.isEmpty()) {
            log.info("Deprovisioned resources for function {}", functionName);
            return;
        }
        if (deleted > 0) {
            throw new PartialDeprovisionException(functionName, KubernetesManagedDeploymentProvider.BACKEND_ID,
                    remaining, failures);
        }
        RuntimeException first = failures.getFirst();
        failures.stream().skip(1).forEach(first::addSuppressed);
        throw first;
    }

    /**
     * Gives the function's pods the environment its spec derives. The runtimes read their deadlines
     * from it once, so a change rolls the pods out; an unchanged environment writes nothing, and
     * the replica count is left alone either way.
     */
    public void updatePodEnvironment(FunctionSpec spec) {
        var deployment = clientProvider.getObject().apps().deployments()
                .inNamespace(resolvedNamespace)
                .withName(KubernetesDeploymentBuilder.deploymentName(spec.name()));
        rollOutEnvironment(deployment, deployment.get(), spec);
    }

    private void rollOutEnvironment(io.fabric8.kubernetes.client.dsl.RollableScalableResource<Deployment> deployment,
                                    Deployment current, FunctionSpec spec) {
        List<EnvVar> env = builder.buildEnvVars(spec);
        if (current == null || env.equals(functionContainer(current).getEnv())) {
            return;
        }
        deployment.edit(edited -> {
            functionContainer(edited).setEnv(env);
            return edited;
        });
        log.info("Rolling out function {} with its new environment", spec.name());
    }

    private static Container functionContainer(Deployment deployment) {
        return deployment.getSpec().getTemplate().getSpec().getContainers().getFirst();
    }

    /**
     * Patches the replica count of a function's Deployment.
     * Used by the internal scaler.
     */
    public void setReplicas(String functionName, int replicas) {
        String name = KubernetesDeploymentBuilder.deploymentName(functionName);
        KubernetesClient client = clientProvider.getObject();
        client.apps().deployments()
                .inNamespace(resolvedNamespace)
                .withName(name)
                .scale(replicas);
        log.debug("Scaled function {} to {} replicas", functionName, replicas);
    }

    public ReplicaStatus getReplicaStatus(String functionName) {
        String name = KubernetesDeploymentBuilder.deploymentName(functionName);
        KubernetesClient client = clientProvider.getObject();
        Deployment deployment = client.apps().deployments()
                .inNamespace(resolvedNamespace)
                .withName(name)
                .get();
        if (deployment == null) {
            return new ReplicaStatus(0, 0);
        }
        Integer desired = deployment.getSpec() == null ? null : deployment.getSpec().getReplicas();
        Integer ready = deployment.getStatus() == null ? null : deployment.getStatus().getReadyReplicas();
        Long generation = deployment.getMetadata() == null ? null : deployment.getMetadata().getGeneration();
        Long observed = deployment.getStatus() == null ? null : deployment.getStatus().getObservedGeneration();
        // A successful scale PATCH can precede the controller's readiness update.
        if (generation != null && (observed == null || observed < generation)) ready = 0;
        return new ReplicaStatus(desired == null ? 0 : desired, ready == null ? 0 : ready);
    }

    public String getResolvedNamespace() {
        return resolvedNamespace;
    }

    private static String resolveNamespace(KubernetesProperties properties) {
        if (properties.namespace() != null && !properties.namespace().isBlank()) {
            return properties.namespace();
        }
        String env = System.getenv("POD_NAMESPACE");
        return env == null || env.isBlank() ? "default" : env;
    }
}
