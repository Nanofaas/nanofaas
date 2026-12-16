package it.unimib.datai.nanofaas.controlplane.registry;

import it.unimib.datai.nanofaas.controlplane.api.FunctionController;
import it.unimib.datai.nanofaas.controlplane.capacity.FunctionCapacityRegistry;
import it.unimib.datai.nanofaas.controlplane.deployment.DeploymentProperties;
import it.unimib.datai.nanofaas.controlplane.deployment.DeploymentProviderResolver;
import it.unimib.datai.nanofaas.controlplane.deployment.ReplicaStatusSnapshot;
import it.unimib.datai.nanofaas.deploymentproviderapi.ProvisionResult;
import it.unimib.datai.nanofaas.deploymentproviderapi.ReplicaStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.InstantSource;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import it.unimib.datai.nanofaas.controlplane.api.ReplicaController;
import static it.unimib.datai.nanofaas.controlplane.registry.FunctionServiceManagedDeploymentTest.deploymentSpec;
import static it.unimib.datai.nanofaas.controlplane.registry.FunctionServiceManagedDeploymentTest.provider;

class ManagedReplicaRouteTest {

    private final FunctionDefaults defaults = new FunctionDefaults(30000, 4, 100, 3);

    @TempDir
    Path tempDir;

    @Test
    void replicaRouteDiscardsAStatusReadFromAReplacedRegistration() throws Exception {
        var provider = provider("k8s");
        when(provider.provision(any())).thenReturn(new ProvisionResult("http://fn-svc:8080/invoke", "k8s"));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(provider.getReplicaStatus("fn")).thenAnswer(_ -> {
            entered.countDown();
            // An uninterruptible provider may deliver its response after invalidation.
            for (;;) {
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("test did not release the provider response");
                    }
                    return new ReplicaStatus(9, 0);
                } catch (InterruptedException ignored) {
                    // Finish the provider request even when the owner cancels its task.
                }
            }
        }).thenReturn(new ReplicaStatus(1, 0));

        var registry = new FunctionRegistry(RegistryFixtures.catalog(tempDir.resolve("functions.json")));
        var resolver = new DeploymentProviderResolver(List.of(provider), new DeploymentProperties(null));
        var locks = new FunctionOperationLocks();
        var capacities = new FunctionCapacityRegistry();
        try (var operations = Executors.newVirtualThreadPerTaskExecutor();
             var snapshot = ReplicaStatusSnapshot.withDefaults(InstantSource.system())) {
            var coordinator = new ManagedDeploymentCoordinator(resolver, registry, locks, capacities, snapshot);
            var service = RegistryFixtures.functionService(registry, defaults, _ -> { }, List.of(),
                    resolver, locks, coordinator);
            var client = WebTestClient.bindToController(new FunctionController(service), new ReplicaController(service)).build();
            var spec = deploymentSpec("fn", null);
            assertThat(service.register(spec)).isPresent();
            var oldRead = operations.submit(() -> client.get().uri("/v1/functions/fn/replicas").exchange());
            try {
                assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
                operations.submit(() -> {
                    assertThat(service.remove("fn")).isPresent();
                    assertThat(service.register(spec)).isPresent();
                }).get(2, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
            oldRead.get(2, TimeUnit.SECONDS).expectStatus().isEqualTo(503)
                    .expectBody().jsonPath("$.error").isEqualTo("SERVICE_UNAVAILABLE");
            client.get().uri("/v1/functions/fn/replicas").exchange()
                    .expectStatus().isOk()
                    .expectBody().jsonPath("$.desiredReplicas").isEqualTo(1)
                    .jsonPath("$.readyReplicas").isEqualTo(0);
        }
    }

    @Test
    void anOwnedReplicaLeaseBlocksManualScaleAndPatchWithoutWritingTheCatalog() throws Exception {
        var provider = provider("k8s");
        when(provider.provision(any())).thenReturn(new ProvisionResult("http://fn-svc:8080/invoke", "k8s"));
        var path = tempDir.resolve("functions.json");
        var registry = new FunctionRegistry(RegistryFixtures.catalog(path));
        var resolver = new DeploymentProviderResolver(List.of(provider), new DeploymentProperties(null));
        var locks = new FunctionOperationLocks();
        var capacities = new FunctionCapacityRegistry();
        try (var snapshot = ReplicaStatusSnapshot.withDefaults(InstantSource.system())) {
            var coordinator = new ManagedDeploymentCoordinator(resolver, registry, locks, capacities, snapshot);
            var service = RegistryFixtures.functionService(registry, defaults, _ -> { }, List.of(),
                    resolver, locks, coordinator);
            var client = WebTestClient.bindToController(new FunctionController(service), new ReplicaController(service)).build();
            assertThat(service.register(deploymentSpec("fn", null))).isPresent();
            capacities.register("fn", defaults.concurrency());
            assertThat(coordinator.acquireReplicaLease(capacities.activeGeneration("fn"), "one-shot",
                    Duration.ofSeconds(30))).isPresent();
            var original = Files.readAllBytes(path);

            client.put().uri("/v1/functions/fn/replicas").contentType(MediaType.APPLICATION_JSON)
                    .bodyValue("{\"replicas\":1}").exchange()
                    .expectStatus().isEqualTo(409)
                    .expectBody().jsonPath("$.error").isEqualTo("REPLICA_CONTROL_OWNED");
            client.patch().uri("/v1/functions/fn").contentType(MediaType.APPLICATION_JSON)
                    .bodyValue("{\"maxRetries\":1}").exchange()
                    .expectStatus().isEqualTo(409)
                    .expectBody().jsonPath("$.error").isEqualTo("REPLICA_CONTROL_OWNED");
            assertThat(Files.readAllBytes(path)).isEqualTo(original);
            verify(provider, never()).setReplicas(eq("fn"), eq(1));
            verify(provider, never()).updateSpec(any());
        }
    }
}
