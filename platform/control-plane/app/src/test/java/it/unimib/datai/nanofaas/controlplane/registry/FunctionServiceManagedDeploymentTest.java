package it.unimib.datai.nanofaas.controlplane.registry;

import it.unimib.datai.nanofaas.controlplaneapi.registry.RegisteredFunction;
import it.unimib.datai.nanofaas.controlplaneapi.registry.FunctionRegistrationListener;
import it.unimib.datai.nanofaas.common.model.ExecutionMode;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.controlplane.api.FunctionController;
import it.unimib.datai.nanofaas.controlplane.capacity.FunctionCapacityRegistry;
import it.unimib.datai.nanofaas.controlplane.deployment.DeploymentProperties;
import it.unimib.datai.nanofaas.controlplane.deployment.DeploymentProviderResolver;
import it.unimib.datai.nanofaas.controlplane.deployment.ReplicaStatusSnapshot;
import it.unimib.datai.nanofaas.deploymentproviderapi.ManagedDeploymentProvider;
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
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class FunctionServiceManagedDeploymentTest {

    private final FunctionDefaults defaults = new FunctionDefaults(30000, 4, 100, 3);

    @TempDir
    Path tempDir;

    @Test
    void register_providerBackedDeployment_persistsMetadataAndEndpoint() {
        ManagedDeploymentProvider provider = provider("k8s");
        when(provider.provision(any())).thenReturn(new ProvisionResult("http://fn-svc:8080/invoke", "k8s"));

        FunctionService service = serviceWithProviders(provider);

        Optional<RegisteredFunction> result = service.register(deploymentSpec("fn", null));

        assertThat(result)
                .isPresent()
                .get()
                .satisfies(registered -> {
                    assertThat(registered.spec().executionMode()).isEqualTo(ExecutionMode.DEPLOYMENT);
                    assertThat(registered.spec().endpointUrl()).isEqualTo("http://fn-svc:8080/invoke");
                });

        assertThat(service.getRegistered("fn"))
                .isPresent()
                .get()
                .satisfies(registered -> {
                    assertThat(registered.deploymentMetadata().requestedExecutionMode()).isEqualTo(ExecutionMode.DEPLOYMENT);
                    assertThat(registered.deploymentMetadata().effectiveExecutionMode()).isEqualTo(ExecutionMode.DEPLOYMENT);
                    assertThat(registered.deploymentMetadata().deploymentBackend()).isEqualTo("k8s");
                    assertThat(registered.deploymentMetadata().degradationReason()).isNull();
                    assertThat(registered.deploymentMetadata().effectiveEndpointUrl()).isEqualTo("http://fn-svc:8080/invoke");
                    assertThat(registered.spec().endpointUrl()).isEqualTo("http://fn-svc:8080/invoke");
                });
    }

    @Test
    void replicaStatusReadDoesNotWaitForAScaleInProgress() throws Exception {
        ManagedDeploymentProvider provider = provider("k8s");
        when(provider.provision(any())).thenReturn(new ProvisionResult("http://fn-svc:8080/invoke", "k8s"));
        when(provider.getReplicaStatus("fn"))
                .thenReturn(new it.unimib.datai.nanofaas.deploymentproviderapi.ReplicaStatus(1, 1));
        var scaling = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        org.mockito.Mockito.doAnswer(call -> { scaling.countDown(); release.await(); return null; })
                .when(provider).setReplicas("fn", 3);
        // A real refresh pool: the default test wiring owns none and rejects every fresh read.
        var registry = RegistryFixtures.registry();
        var locks = new FunctionOperationLocks();
        var resolver = new DeploymentProviderResolver(List.of(provider), new DeploymentProperties(null));
        // A blocked scale operation must not occupy the only common-pool worker on a two-CPU runner.
        try (var operations = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
             var snapshot = it.unimib.datai.nanofaas.controlplane.deployment.ReplicaStatusSnapshot
                     .withDefaults(java.time.InstantSource.system())) {
            var coordinator = new ManagedDeploymentCoordinator(resolver, registry, locks,
                    new it.unimib.datai.nanofaas.controlplane.capacity.FunctionCapacityRegistry(), snapshot);
            FunctionService service = RegistryFixtures.functionService(registry, defaults, _ -> { }, List.of(),
                    resolver, locks, coordinator);
            service.register(deploymentSpec("fn", null));

            var scale = operations.submit(() -> service.setReplicas("fn", 3));
            try {
                assertThat(scaling.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                var status = operations.submit(() -> service.getReplicaStatus("fn"))
                        .get(1, java.util.concurrent.TimeUnit.SECONDS);
                assertThat(status).isPresent();
                assertThat(status.get().readyReplicas()).isEqualTo(1);
            } finally {
                release.countDown();
                assertThat(scale.get(2, java.util.concurrent.TimeUnit.SECONDS)).contains(3);
            }
        }
    }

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
            var client = WebTestClient.bindToController(new FunctionController(service)).build();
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
            var client = WebTestClient.bindToController(new FunctionController(service)).build();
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

    @Test
    void register_withoutProviderAndWithEndpoint_rejectsDeploymentAndAllowsExplicitExternal() {
        FunctionService service = serviceWithProviders();
        var client = WebTestClient.bindToController(new FunctionController(service)).build();
        var spec = deploymentSpec("fn", "http://external:8080/invoke");

        client.post().uri("/v1/functions").bodyValue(spec).exchange()
                .expectStatus().isEqualTo(503)
                .expectBody()
                .jsonPath("$.error").isEqualTo("SERVICE_UNAVAILABLE");
        assertThat(service.getRegistered("fn")).isEmpty();

        client.post().uri("/v1/functions").bodyValue(spec.withEndpoint(spec.endpointUrl(), ExecutionMode.EXTERNAL))
                .exchange().expectStatus().isCreated()
                .expectBody()
                .jsonPath("$.requestedExecutionMode").isEqualTo("EXTERNAL")
                .jsonPath("$.effectiveExecutionMode").isEqualTo("EXTERNAL")
                .jsonPath("$.endpointUrl").isEqualTo(spec.endpointUrl())
                .jsonPath("$.degradationReason").doesNotExist();
    }

    @Test
    void register_rejectsProviderReturningUnmanagedExecution() {
        var provider = provider("k8s");
        when(provider.provision(any())).thenReturn(new ProvisionResult(
                "http://external:8080/invoke", null, ExecutionMode.EXTERNAL, "fallback", Map.of()));
        var service = serviceWithProviders(provider);

        assertThatThrownBy(() -> service.register(deploymentSpec("fn", null)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("DEPLOYMENT");
        assertThat(service.getRegistered("fn")).isEmpty();
    }

    @Test
    void remove_usesEffectiveProviderForDeprovision() {
        ManagedDeploymentProvider provider = provider("k8s");
        when(provider.provision(any())).thenReturn(new ProvisionResult("http://fn-svc:8080/invoke", "k8s"));

        FunctionService service = serviceWithProviders(provider);
        assertThat(service.register(deploymentSpec("fn", null))).isPresent();

        assertThat(service.remove("fn")).isPresent();

        verify(provider).deprovision("fn");
    }

    @Test
    void listenerFailure_rollsBackUsingProvisioningProvider() {
        ManagedDeploymentProvider provider = provider("k8s");
        when(provider.provision(any())).thenReturn(new ProvisionResult("http://fn-svc:8080/invoke", "k8s"));

        FunctionRegistrationListener listener = mock(FunctionRegistrationListener.class);
        doThrow(new IllegalStateException("listener failure")).when(listener).onRegister(any());

        FunctionService service = RegistryFixtures.functionService(
                RegistryFixtures.registry(),
                defaults,
                _ -> { },
                List.of(listener),
                new DeploymentProviderResolver(List.of(provider), new DeploymentProperties(null))
        );

        FunctionSpec functionSpec = deploymentSpec("fn", null);
        assertThatThrownBy(() -> service.register(functionSpec))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("listener failure");

        verify(provider).deprovision("fn");
        assertThat(service.get("fn")).isEmpty();
        assertThat(service.getRegistered("fn")).isEmpty();
    }

    @Test
    void remove_catalogFailure_reconcilesExactPersistedBackend() {
        FunctionServiceTest.ControllableCatalog catalog =
                new FunctionServiceTest.ControllableCatalog(tempDir.resolve("functions.json"));
        FunctionRegistry registry = new FunctionRegistry(catalog);
        ManagedDeploymentProvider provider = provider("k8s");
        Map<String, String> deploymentObjects = Map.of("deployment", "fn-deploy", "service", "fn-svc");
        when(provider.provision(any())).thenReturn(new ProvisionResult("http://fn-svc:8080/invoke", "k8s", deploymentObjects));
        when(provider.reconcile(any(), eq(5), eq(deploymentObjects)))
                .thenReturn(new ProvisionResult("http://fn-svc:8080/invoke", "k8s", deploymentObjects));
        FunctionService service = RegistryFixtures.functionService(
                registry,
                defaults,
                _ -> { },
                List.of(),
                new DeploymentProviderResolver(List.of(provider), new DeploymentProperties(null))
        );

        assertThat(service.register(deploymentSpec("fn", null))).isPresent();
        assertThat(service.setReplicas("fn", 5)).contains(5);

        catalog.failSaves(true);

        assertThatThrownBy(() -> service.remove("fn"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("catalog failure");

        assertThat(service.get("fn")).isPresent();
        verify(provider).deprovision("fn");
        verify(provider).reconcile(
                argThat(spec -> spec.name().equals("fn")),
                eq(5),
                eq(deploymentObjects));
    }

    @Test
    void update_ofADeploymentFunction_pushesTheNewSpecToItsBackend() {
        ManagedDeploymentProvider provider = provider("k8s");
        when(provider.provision(any())).thenReturn(new ProvisionResult("http://fn-svc:8080/invoke", "k8s"));
        FunctionService service = serviceWithProviders(provider);
        service.register(deploymentSpec("fn", null));

        service.update("fn", new FunctionUpdateRequest(8, 120_000, null, null));

        // Whatever the backend derived from the spec at provisioning time — the container proxy's
        // single-hop timeout and admission bound — has to follow the PATCH, or the deployment keeps
        // enforcing the values it was born with while the caller believes the new ones.
        verify(provider).updateSpec(argThat(spec ->
                spec.name().equals("fn") && spec.timeoutMs() == 120_000 && spec.concurrency() == 8));
    }

    @Test
    void update_ofANonDeploymentFunction_touchesNoBackend() {
        ManagedDeploymentProvider provider = provider("k8s");
        FunctionService service = serviceWithProviders(provider);
        service.register(deploymentSpec("fn", null).withEndpoint("http://external:8080/invoke", ExecutionMode.EXTERNAL));

        service.update("fn", new FunctionUpdateRequest(8, 120_000, null, null));

        verify(provider, never()).updateSpec(any());
    }

    private FunctionService serviceWithProviders(ManagedDeploymentProvider... providers) {
        return RegistryFixtures.functionService(
                RegistryFixtures.registry(),
                defaults,
                _ -> { },
                List.of(),
                new DeploymentProviderResolver(List.of(providers), new DeploymentProperties(null))
        );
    }

    private static ManagedDeploymentProvider provider(String backendId) {
        ManagedDeploymentProvider provider = mock(ManagedDeploymentProvider.class);
        when(provider.backendId()).thenReturn(backendId);
        when(provider.isAvailable()).thenReturn(true);
        when(provider.supports(any())).thenReturn(true);
        return provider;
    }

    private static FunctionSpec deploymentSpec(String name, String endpointUrl) {
        return new FunctionSpec(
                name,
                "img:latest",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                endpointUrl,
                ExecutionMode.DEPLOYMENT,
                null,
                null,
                null
        );
    }
}
