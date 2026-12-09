package it.unimib.datai.nanofaas.modules.k8s.dispatch;

import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentStatusBuilder;
import io.fabric8.kubernetes.api.model.autoscaling.v2.HorizontalPodAutoscaler;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import io.fabric8.mockwebserver.http.RecordedRequest;
import it.unimib.datai.nanofaas.common.model.*;
import it.unimib.datai.nanofaas.modules.k8s.config.KubernetesProperties;
import it.unimib.datai.nanofaas.controlplane.deployment.ProvisionResult;
import it.unimib.datai.nanofaas.controlplane.deployment.ReplicaStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@EnableKubernetesMockClient(crud = true)
class KubernetesResourceManagerTest {
    KubernetesClient client;
    KubernetesMockServer server;

    private KubernetesResourceManager resourceManager;

    @BeforeEach
    void setUp() {
        KubernetesProperties properties = new KubernetesProperties("default", null);
        @SuppressWarnings("unchecked")
        ObjectProvider<KubernetesClient> clientProvider = mock(ObjectProvider.class);
        when(clientProvider.getObject()).thenReturn(client);
        resourceManager = new KubernetesResourceManager(clientProvider, properties);
    }

    private FunctionSpec spec(ScalingConfig scaling) {
        return new FunctionSpec(
                "echo", "nanofaas/java-warm-echo:0.5.0",
                List.of(), Map.of(),
                null, 30000, 4, 100, 3,
                null, ExecutionMode.DEPLOYMENT, RuntimeMode.HTTP, null,
                scaling
        );
    }

    private static Map<String, String> objects(String namespace, String deployment, String service) {
        return Map.of(
                ProvisionResult.NAMESPACE, namespace,
                ProvisionResult.DEPLOYMENT, deployment,
                ProvisionResult.SERVICE, service);
    }

    private List<String> drainRequests() throws Exception {
        List<String> log = new ArrayList<>();
        RecordedRequest request;
        while ((request = server.takeRequest(200, TimeUnit.MILLISECONDS)) != null) {
            log.add(request.getMethod() + " " + request.getPath());
        }
        return log;
    }

    @Test
    void provision_createsDeploymentAndService() {
        ScalingConfig scaling = new ScalingConfig(ScalingStrategy.INTERNAL, 1, 10,
                List.of(new ScalingMetric("queue_depth", "5", null)));

        resourceManager.provision(spec(scaling));

        // Verify Deployment created
        Deployment dep = client.apps().deployments().inNamespace("default").withName("fn-echo").get();
        assertNotNull(dep);
        assertEquals(1, dep.getSpec().getReplicas());

        // Verify Service created
        var svc = client.services().inNamespace("default").withName("fn-echo").get();
        assertNotNull(svc);
        assertEquals("ClusterIP", svc.getSpec().getType());
    }

    @Test
    void provision_serviceCreationFailure_removesNewDeployment() {
        ScalingConfig scaling = new ScalingConfig(ScalingStrategy.INTERNAL, 1, 10,
                List.of(new ScalingMetric("queue_depth", "5", null)));
        server.expect().post()
                .withPath("/api/v1/namespaces/default/services")
                .andReturn(422, "service creation failed")
                .once();

        FunctionSpec deploymentSpec = spec(scaling);
        assertThrows(RuntimeException.class, () -> resourceManager.provision(deploymentSpec));

        assertNull(client.apps().deployments().inNamespace("default").withName("fn-echo").get());
        assertNull(client.services().inNamespace("default").withName("fn-echo").get());
    }

    @Test
    void provision_serviceCreationFailure_preservesExistingDeployment() {
        ScalingConfig scaling = new ScalingConfig(ScalingStrategy.INTERNAL, 1, 10,
                List.of(new ScalingMetric("queue_depth", "5", null)));
        KubernetesDeploymentBuilder deploymentBuilder = new KubernetesDeploymentBuilder(
                new KubernetesProperties("default", null));
        client.apps().deployments().inNamespace("default")
                .resource(deploymentBuilder.buildDeployment(spec(scaling)))
                .create();
        String existingUid = client.apps().deployments().inNamespace("default")
                .withName("fn-echo").get().getMetadata().getUid();
        server.expect().post()
                .withPath("/api/v1/namespaces/default/services")
                .andReturn(422, "service creation failed")
                .once();

        FunctionSpec deploymentSpec = spec(scaling);
        assertThrows(RuntimeException.class, () -> resourceManager.provision(deploymentSpec));

        Deployment deployment = client.apps().deployments().inNamespace("default").withName("fn-echo").get();
        assertNotNull(deployment);
        assertEquals(existingUid, deployment.getMetadata().getUid());
        assertNull(client.services().inNamespace("default").withName("fn-echo").get());
    }

    @Test
    void provision_hpaCreationFailure_removesNewServiceAndDeployment() {
        ScalingConfig scaling = new ScalingConfig(ScalingStrategy.HPA, 1, 5,
                List.of(new ScalingMetric("cpu", "80", null)));
        server.expect().post()
                .withPath("/apis/autoscaling/v2/namespaces/default/horizontalpodautoscalers")
                .andReturn(422, "hpa creation failed")
                .once();

        FunctionSpec deploymentSpec = spec(scaling);
        assertThrows(RuntimeException.class, () -> resourceManager.provision(deploymentSpec));

        assertNull(client.autoscaling().v2().horizontalPodAutoscalers()
                .inNamespace("default").withName("fn-echo").get());
        assertNull(client.services().inNamespace("default").withName("fn-echo").get());
        assertNull(client.apps().deployments().inNamespace("default").withName("fn-echo").get());
    }

    @Test
    void provision_createsHpaForHpaStrategy() {
        ScalingConfig scaling = new ScalingConfig(ScalingStrategy.HPA, 1, 5,
                List.of(new ScalingMetric("cpu", "80", null)));

        resourceManager.provision(spec(scaling));

        HorizontalPodAutoscaler hpa = client.autoscaling().v2().horizontalPodAutoscalers()
                .inNamespace("default").withName("fn-echo").get();
        assertNotNull(hpa);
        assertEquals(1, hpa.getSpec().getMinReplicas());
        assertEquals(5, hpa.getSpec().getMaxReplicas());
    }

    @Test
    void provision_doesNotCreateHpaForInternalStrategy() {
        ScalingConfig scaling = new ScalingConfig(ScalingStrategy.INTERNAL, 1, 10,
                List.of(new ScalingMetric("queue_depth", "5", null)));

        resourceManager.provision(spec(scaling));

        HorizontalPodAutoscaler hpa = client.autoscaling().v2().horizontalPodAutoscalers()
                .inNamespace("default").withName("fn-echo").get();
        assertNull(hpa);
    }

    @Test
    void provision_doesNotCreateHpaForNoneStrategy() {
        ScalingConfig scaling = new ScalingConfig(ScalingStrategy.NONE, 2, 10, List.of());

        resourceManager.provision(spec(scaling));

        HorizontalPodAutoscaler hpa = client.autoscaling().v2().horizontalPodAutoscalers()
                .inNamespace("default").withName("fn-echo").get();
        assertNull(hpa);

        // But Deployment should still be created
        Deployment dep = client.apps().deployments().inNamespace("default").withName("fn-echo").get();
        assertNotNull(dep);
    }

    @Test
    void deprovision_deletesAllResources() {
        ScalingConfig scaling = new ScalingConfig(ScalingStrategy.HPA, 1, 5,
                List.of(new ScalingMetric("cpu", "80", null)));
        resourceManager.provision(spec(scaling));

        // Verify resources exist
        assertNotNull(client.apps().deployments().inNamespace("default").withName("fn-echo").get());
        assertNotNull(client.services().inNamespace("default").withName("fn-echo").get());

        resourceManager.deprovision("echo");

        // Verify resources deleted
        assertNull(client.apps().deployments().inNamespace("default").withName("fn-echo").get());
        assertNull(client.services().inNamespace("default").withName("fn-echo").get());
    }

    /** #298: a failed delete after another succeeded is partial, and the rest is still attempted. */
    @Test
    void deprovision_attemptsEveryDeleteAndReportsWhatIsLeft() {
        ScalingConfig scaling = new ScalingConfig(ScalingStrategy.HPA, 1, 5,
                List.of(new ScalingMetric("cpu", "80", null)));
        resourceManager.provision(spec(scaling));
        server.expect().delete().withPath("/api/v1/namespaces/default/services/fn-echo")
                .andReturn(403, "forbidden").always();

        var partial = org.junit.jupiter.api.Assertions.assertThrows(
                it.unimib.datai.nanofaas.controlplane.deployment.PartialDeprovisionException.class,
                () -> resourceManager.deprovision("echo"));

        assertEquals(List.of("service/fn-echo"), partial.remainingResources());
        assertNull(client.autoscaling().v2().horizontalPodAutoscalers().inNamespace("default").withName("fn-echo").get());
        assertNull(client.apps().deployments().inNamespace("default").withName("fn-echo").get());
        assertNotNull(client.services().inNamespace("default").withName("fn-echo").get());
    }

    /** #298: when nothing could be deleted, nothing was lost: an ordinary failure, so the caller may restore. */
    @Test
    void deprovision_thatDeletesNothingFailsOrdinarily() {
        resourceManager.provision(spec(new ScalingConfig(ScalingStrategy.HPA, 1, 5,
                List.of(new ScalingMetric("cpu", "80", null)))));
        for (String path : List.of(
                "/apis/autoscaling/v2/namespaces/default/horizontalpodautoscalers/fn-echo",
                "/api/v1/namespaces/default/services/fn-echo",
                "/apis/apps/v1/namespaces/default/deployments/fn-echo")) {
            server.expect().delete().withPath(path).andReturn(403, "forbidden").always();
        }

        var failure = org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class,
                () -> resourceManager.deprovision("echo"));

        org.junit.jupiter.api.Assertions.assertFalse(
                failure instanceof it.unimib.datai.nanofaas.controlplane.deployment.PartialDeprovisionException);
        assertEquals(2, failure.getSuppressed().length);
    }

    /** #361: recovery gives an existing Deployment the persisted spec's environment. */
    @Test
    void reconcile_restoresThePersistedTimeoutOnAnExistingDeployment() {
        var scaling = new ScalingConfig(ScalingStrategy.INTERNAL, 1, 10,
                List.of(new ScalingMetric("queue_depth", "5", null)));
        var old = spec(scaling);
        resourceManager.provision(old);
        assertEquals("30000", deploymentTimeout());
        var persisted = new FunctionSpec(old.name(), old.image(), old.command(), old.env(), old.resources(),
                50000, old.concurrency(), old.queueSize(), old.maxRetries(), old.endpointUrl(),
                old.executionMode(), old.runtimeMode(), old.runtimeCommand(), old.scalingConfig());

        resourceManager.reconcile(persisted, 1, objects("default", "fn-echo", "fn-echo"));

        assertEquals("50000", deploymentTimeout());
    }

    private String deploymentTimeout() {
        return client.apps().deployments().inNamespace("default").withName("fn-echo").get()
                .getSpec().getTemplate().getSpec().getContainers().getFirst().getEnv()
                .stream().filter(env -> "TIMEOUT_MS".equals(env.getName()))
                .findFirst().orElseThrow().getValue();
    }

    @Test
    void replicaStatus_isZeroWhenDeploymentNotFound() {
        assertEquals(0, resourceManager.getReplicaStatus("nonexistent").readyReplicas());
    }

    @Test
    void getReplicaStatus_readsDesiredAndReadyFromOneDeployment() {
        resourceManager.provision(spec(new ScalingConfig(
                ScalingStrategy.INTERNAL,
                1,
                10,
                List.of(new ScalingMetric("queue_depth", "5", null))
        )));
        Deployment deployment = client.apps().deployments()
                .inNamespace("default")
                .withName("fn-echo")
                .get();
        deployment.getSpec().setReplicas(4);
        deployment = client.apps().deployments().inNamespace("default").resource(deployment).update();
        deployment.setStatus(new DeploymentStatusBuilder().withReadyReplicas(2)
                .withObservedGeneration(deployment.getMetadata().getGeneration()).build());
        client.apps().deployments().inNamespace("default").resource(deployment).updateStatus();

        assertEquals(new ReplicaStatus(4, 2), resourceManager.getReplicaStatus("echo"));
    }

    @Test
    void readinessWaitsForTheDeploymentControllerToObserveTheNewTarget() {
        for (Long observed : new Long[] {2L, null, 3L}) {
            Deployment deployment = new io.fabric8.kubernetes.api.model.apps.DeploymentBuilder()
                    .withNewMetadata().withName("fn-echo").withGeneration(3L).endMetadata()
                    .withNewSpec().withReplicas(1).endSpec()
                    .withNewStatus().withObservedGeneration(observed).withReadyReplicas(1).endStatus()
                    .build();
            server.expect().get().withPath("/apis/apps/v1/namespaces/default/deployments/fn-echo")
                    .andReturn(200, deployment).once();
            assertEquals(new ReplicaStatus(1, Long.valueOf(3).equals(observed) ? 1 : 0),
                    resourceManager.getReplicaStatus("echo"));
        }
    }

    @Test
    void provision_isIdempotent() {
        ScalingConfig scaling = new ScalingConfig(ScalingStrategy.INTERNAL, 1, 10,
                List.of(new ScalingMetric("queue_depth", "5", null)));

        resourceManager.provision(spec(scaling));
        resourceManager.provision(spec(scaling));

        // Should still have exactly one Deployment
        var deps = client.apps().deployments().inNamespace("default").list().getItems();
        assertEquals(1, deps.size());
    }

    @Test
    void provision_updatesExistingResourcesWithoutDeletingFirst() {
        ScalingConfig scaling = new ScalingConfig(ScalingStrategy.INTERNAL, 1, 10,
                List.of(new ScalingMetric("queue_depth", "5", null)));

        resourceManager.provision(spec(scaling));
        String firstDeploymentUid = client.apps().deployments()
                .inNamespace("default").withName("fn-echo").get().getMetadata().getUid();
        String firstServiceUid = client.services().inNamespace("default").withName("fn-echo").get().getMetadata().getUid();

        resourceManager.provision(spec(scaling));

        assertNotNull(client.apps().deployments().inNamespace("default").withName("fn-echo").get());
        assertEquals(firstDeploymentUid, client.apps().deployments()
                .inNamespace("default").withName("fn-echo").get().getMetadata().getUid());
        assertEquals(firstServiceUid, client.services().inNamespace("default").withName("fn-echo").get().getMetadata().getUid());
        assertEquals(1, client.apps().deployments().inNamespace("default").list().getItems().size());
        assertEquals(1, client.services().inNamespace("default").list().getItems().size());
    }

    @Test
    void provision_updatesExistingHpaWithoutDeletingFirst() {
        ScalingConfig hpa = new ScalingConfig(ScalingStrategy.HPA, 1, 5,
                List.of(new ScalingMetric("cpu", "80", null)));

        resourceManager.provision(spec(hpa));
        String firstHpaUid = client.autoscaling().v2().horizontalPodAutoscalers()
                .inNamespace("default").withName("fn-echo").get().getMetadata().getUid();

        resourceManager.provision(spec(hpa));

        assertEquals(firstHpaUid, client.autoscaling().v2().horizontalPodAutoscalers()
                .inNamespace("default").withName("fn-echo").get().getMetadata().getUid());
        assertEquals(1, client.autoscaling().v2().horizontalPodAutoscalers()
                .inNamespace("default").list().getItems().size());
    }

    @Test
    void provision_deletesStaleHpaWhenStrategyChangesFromHpa() {
        ScalingConfig hpa = new ScalingConfig(ScalingStrategy.HPA, 1, 5,
                List.of(new ScalingMetric("cpu", "80", null)));
        ScalingConfig internal = new ScalingConfig(ScalingStrategy.INTERNAL, 1, 10,
                List.of(new ScalingMetric("queue_depth", "5", null)));

        resourceManager.provision(spec(hpa));
        assertNotNull(client.autoscaling().v2().horizontalPodAutoscalers()
                .inNamespace("default").withName("fn-echo").get());

        resourceManager.provision(spec(internal));

        assertNull(client.autoscaling().v2().horizontalPodAutoscalers()
                .inNamespace("default").withName("fn-echo").get());
    }

    @Test
    void reconcile_deletesStaleHpaWhenNotHpaManaged() {
        ScalingConfig hpa = new ScalingConfig(ScalingStrategy.HPA, 1, 5,
                List.of(new ScalingMetric("cpu", "80", null)));
        ScalingConfig internal = new ScalingConfig(ScalingStrategy.INTERNAL, 1, 10,
                List.of(new ScalingMetric("queue_depth", "5", null)));

        resourceManager.provision(spec(hpa));
        assertNotNull(client.autoscaling().v2().horizontalPodAutoscalers()
                .inNamespace("default").withName("fn-echo").get());

        resourceManager.reconcile(spec(internal), 1, objects("default", "fn-echo", "fn-echo"));

        assertNull(client.autoscaling().v2().horizontalPodAutoscalers()
                .inNamespace("default").withName("fn-echo").get());
    }

    @Test
    void reconcile_preservesExistingDeploymentAndService() throws Exception {
        ScalingConfig scaling = new ScalingConfig(ScalingStrategy.INTERNAL, 1, 10,
                List.of(new ScalingMetric("queue_depth", "5", null)));
        resourceManager.provision(spec(scaling));
        Deployment deployment = client.apps().deployments().inNamespace("default").withName("fn-echo").get();
        var service = client.services().inNamespace("default").withName("fn-echo").get();
        String deploymentUid = deployment.getMetadata().getUid();
        String serviceUid = service.getMetadata().getUid();
        int replicas = deployment.getSpec().getReplicas();
        String serviceType = service.getSpec().getType();
        drainRequests();

        resourceManager.reconcile(spec(scaling), 1, objects("default", "fn-echo", "fn-echo"));

        assertEquals(List.of(
                        "GET /apis/apps/v1/namespaces/default/deployments/fn-echo",
                        "GET /api/v1/namespaces/default/services/fn-echo",
                        "GET /apis/autoscaling/v2/namespaces/default/horizontalpodautoscalers/fn-echo"),
                drainRequests());

        Deployment afterDeployment = client.apps().deployments().inNamespace("default").withName("fn-echo").get();
        var afterService = client.services().inNamespace("default").withName("fn-echo").get();
        assertEquals(deploymentUid, afterDeployment.getMetadata().getUid());
        assertEquals(serviceUid, afterService.getMetadata().getUid());
        assertEquals(replicas, afterDeployment.getSpec().getReplicas());
        assertEquals(serviceType, afterService.getSpec().getType());
        assertEquals(1, client.apps().deployments().inNamespace("default").list().getItems().size());
        assertEquals(1, client.services().inNamespace("default").list().getItems().size());
    }

    @Test
    void reconcile_createsMissingDeploymentAndService() {
        ScalingConfig scaling = new ScalingConfig(ScalingStrategy.INTERNAL, 2, 10,
                List.of(new ScalingMetric("queue_depth", "5", null)));

        resourceManager.reconcile(spec(scaling), 3, objects("default", "fn-echo", "fn-echo"));

        Deployment deployment = client.apps().deployments().inNamespace("default").withName("fn-echo").get();
        assertNotNull(deployment);
        assertEquals(3, deployment.getSpec().getReplicas());
        assertNotNull(client.services().inNamespace("default").withName("fn-echo").get());
    }

    @Test
    void reconcile_patchesNonHpaDeploymentToDesiredReplicasIncludingZero() {
        ScalingConfig scaling = new ScalingConfig(ScalingStrategy.INTERNAL, 1, 10,
                List.of(new ScalingMetric("queue_depth", "5", null)));
        resourceManager.provision(spec(scaling));

        resourceManager.reconcile(spec(scaling), 0, objects("default", "fn-echo", "fn-echo"));
        assertEquals(0, client.apps().deployments().inNamespace("default").withName("fn-echo").get().getSpec().getReplicas());

        resourceManager.reconcile(spec(scaling), 3, objects("default", "fn-echo", "fn-echo"));
        assertEquals(3, client.apps().deployments().inNamespace("default").withName("fn-echo").get().getSpec().getReplicas());
    }

    @Test
    void reconcile_hpaManagedLeavesReplicasAloneAndRecreatesMissingHpa() {
        ScalingConfig hpa = new ScalingConfig(ScalingStrategy.HPA, 1, 5,
                List.of(new ScalingMetric("cpu", "80", null)));
        resourceManager.provision(spec(hpa));
        int replicas = client.apps().deployments().inNamespace("default").withName("fn-echo").get().getSpec().getReplicas();
        client.autoscaling().v2().horizontalPodAutoscalers()
                .inNamespace("default").withName("fn-echo").delete();
        assertNull(client.autoscaling().v2().horizontalPodAutoscalers()
                .inNamespace("default").withName("fn-echo").get());

        resourceManager.reconcile(spec(hpa), 7, objects("default", "fn-echo", "fn-echo"));

        assertEquals(replicas, client.apps().deployments().inNamespace("default").withName("fn-echo").get().getSpec().getReplicas());
        HorizontalPodAutoscaler recreatedHpa = client.autoscaling().v2().horizontalPodAutoscalers()
                .inNamespace("default").withName("fn-echo").get();
        assertNotNull(recreatedHpa);
        assertEquals(1, recreatedHpa.getSpec().getMinReplicas());
        assertEquals(5, recreatedHpa.getSpec().getMaxReplicas());
    }

    @Test
    void reconcile_preservesExistingHpa() throws Exception {
        ScalingConfig hpa = new ScalingConfig(ScalingStrategy.HPA, 1, 5,
                List.of(new ScalingMetric("cpu", "80", null)));
        resourceManager.provision(spec(hpa));
        String hpaUid = client.autoscaling().v2().horizontalPodAutoscalers()
                .inNamespace("default").withName("fn-echo").get().getMetadata().getUid();
        drainRequests();

        resourceManager.reconcile(spec(hpa), 7, objects("default", "fn-echo", "fn-echo"));

        assertTrue(drainRequests().stream().allMatch(request -> request.startsWith("GET")));

        assertEquals(hpaUid, client.autoscaling().v2().horizontalPodAutoscalers()
                .inNamespace("default").withName("fn-echo").get().getMetadata().getUid());
        assertEquals(1, client.autoscaling().v2().horizontalPodAutoscalers()
                .inNamespace("default").list().getItems().size());
    }

    @Test
    void reconcile_failsOnMalformedPersistedNames() {
        ScalingConfig scaling = new ScalingConfig(ScalingStrategy.INTERNAL, 1, 10,
                List.of(new ScalingMetric("queue_depth", "5", null)));

        FunctionSpec functionSpec = spec(scaling);
        Map<String, String> missingNamespace = Map.of(ProvisionResult.DEPLOYMENT, "fn-echo", ProvisionResult.SERVICE, "fn-echo");
        Map<String, String> blankService = objects("default", " ", "fn-echo");
        assertThrows(IllegalArgumentException.class, () -> resourceManager.reconcile(functionSpec, 1, missingNamespace));
        assertThrows(IllegalArgumentException.class, () -> resourceManager.reconcile(functionSpec, 1, blankService));
    }

    /** #308: the record from another namespace must not address this namespace's same-named resources. */
    @Test
    void verifyDeploymentObjects_rejectsARecordThisConfigurationDoesNotAddress() {
        assertThrows(IllegalArgumentException.class,
                () -> resourceManager.verifyDeploymentObjects("echo", objects("other-ns", "fn-echo", "fn-echo")));
        assertThrows(IllegalArgumentException.class,
                () -> resourceManager.verifyDeploymentObjects("echo", objects("default", "fn-other", "fn-echo")));
        resourceManager.verifyDeploymentObjects("echo", objects("default", "fn-echo", "fn-echo"));
        // A registration from before deployment objects were recorded has nothing to compare.
        resourceManager.verifyDeploymentObjects("echo", Map.of());
    }

    @Test
    void reconcile_failsOnMismatchedPersistedNames() {
        ScalingConfig scaling = new ScalingConfig(ScalingStrategy.INTERNAL, 1, 10,
                List.of(new ScalingMetric("queue_depth", "5", null)));

        FunctionSpec functionSpec = spec(scaling);
        Map<String, String> mismatchedDeployment = objects("default", "fn-other", "fn-echo");
        Map<String, String> mismatchedNamespace = objects("other-ns", "fn-echo", "fn-echo");
        assertThrows(IllegalArgumentException.class, () -> resourceManager.reconcile(functionSpec, 1, mismatchedDeployment));
        assertThrows(IllegalArgumentException.class, () -> resourceManager.reconcile(functionSpec, 1, mismatchedNamespace));
    }
}
