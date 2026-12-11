package it.unimib.datai.nanofaas.controlplane.registry;

import it.unimib.datai.nanofaas.controlplaneapi.registry.FunctionRegistrationListener;
import it.unimib.datai.nanofaas.controlplaneapi.registry.DeploymentMetadata;
import it.unimib.datai.nanofaas.controlplaneapi.registry.RegisteredFunction;
import it.unimib.datai.nanofaas.common.model.ExecutionMode;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.controlplane.deployment.DeploymentProperties;
import it.unimib.datai.nanofaas.controlplane.deployment.DeploymentProviderResolver;
import it.unimib.datai.nanofaas.deploymentproviderapi.ManagedDeploymentProvider;
import it.unimib.datai.nanofaas.deploymentproviderapi.ProvisionResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultApplicationArguments;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A managed function whose reconcile fails at startup is held unavailable, not dropped. The backend
 * failing one read must not keep it out until the next restart: the restorer retries it.
 */
class FunctionRestoreRetryTest {
    private static final ProvisionResult RECONCILED =
            new ProvisionResult("http://echo-restored/invoke", "k8s", Map.of("deployment", "echo"));

    @TempDir
    Path tempDir;

    private final ManagedDeploymentProvider provider = provider();
    private final DeploymentProviderResolver resolver =
            new DeploymentProviderResolver(List.of(provider), new DeploymentProperties(null));

    @Test
    void aFunctionWhoseReconcileFailedAtStartupComesBackOnceTheBackendAnswers() {
        FunctionServiceTest.ControllableCatalog catalog = catalog();
        FunctionRegistry registry = new FunctionRegistry(catalog);
        registry.put(managed("echo"));
        when(provider.reconcile(any(), anyInt(), anyMap()))
                .thenThrow(new IllegalStateException("the API server did not answer in time"))
                .thenReturn(RECONCILED);
        FunctionRegistrationListener listener = mock(FunctionRegistrationListener.class);
        try (FunctionCatalogRestorer restorer = RegistryFixtures.restorer(registry, resolver, List.of(listener))) {
            restorer.run(new DefaultApplicationArguments());
            assertThat(registry.getRegistered("echo")).isEmpty();

            restorer.retryPendingRestores();

            assertThat(registry.getRegistered("echo")).hasValueSatisfying(function ->
                    assertThat(function.spec().endpointUrl()).isEqualTo("http://echo-restored/invoke"));
            assertThat(registry.applicationState().isUnavailable("echo")).isFalse();
            verify(listener).onRegister(registry.getRegistered("echo").orElseThrow().spec());
            assertThat(new FunctionRegistry(catalog).listRegisteredForRecovery())
                    .extracting(function -> function.spec().endpointUrl())
                    .containsExactly("http://echo-restored/invoke");
        }
    }

    @Test
    void theRetryRunsOnItsOwnUntilTheFunctionIsBack() {
        FunctionRegistry registry = new FunctionRegistry(catalog());
        registry.put(managed("echo"));
        when(provider.reconcile(any(), anyInt(), anyMap()))
                .thenThrow(new IllegalStateException("not yet"))
                .thenThrow(new IllegalStateException("still not"))
                .thenReturn(RECONCILED);
        try (FunctionCatalogRestorer restorer =
                     RegistryFixtures.restorer(registry, resolver, List.of(), Duration.ofMillis(20))) {
            restorer.run(new DefaultApplicationArguments());

            await().atMost(Duration.ofSeconds(2)).until(() -> registry.getRegistered("echo").isPresent());
            verify(provider, times(3)).reconcile(any(), anyInt(), anyMap());
        }
    }

    @Test
    void aFunctionDeletedWhileItWaitedIsNotBroughtBack() {
        FunctionRegistry registry = new FunctionRegistry(catalog());
        registry.put(managed("echo"));
        when(provider.reconcile(any(), anyInt(), anyMap()))
                .thenThrow(new IllegalStateException("the API server did not answer in time"))
                .thenReturn(RECONCILED);
        FunctionService service = service(registry);
        try (FunctionCatalogRestorer restorer = RegistryFixtures.restorer(registry, resolver, List.of())) {
            restorer.run(new DefaultApplicationArguments());
            assertThat(service.remove("echo")).isPresent();

            restorer.retryPendingRestores();

            verify(provider, times(1)).reconcile(any(), anyInt(), anyMap());
            assertThat(registry.listRegisteredForRecovery()).isEmpty();
        }
    }

    @Test
    void aFailedListenerLeavesTheFunctionWaitingForTheNextRetry() {
        FunctionRegistry registry = new FunctionRegistry(catalog());
        registry.put(managed("echo"));
        when(provider.reconcile(any(), anyInt(), anyMap()))
                .thenThrow(new IllegalStateException("the API server did not answer in time"))
                .thenReturn(RECONCILED);
        FunctionRegistrationListener first = mock(FunctionRegistrationListener.class);
        FunctionRegistrationListener second = mock(FunctionRegistrationListener.class);
        doThrow(new IllegalStateException("queue not ready")).doNothing().when(second).onRegister(any());
        try (FunctionCatalogRestorer restorer = RegistryFixtures.restorer(registry, resolver, List.of(first, second))) {
            restorer.run(new DefaultApplicationArguments());

            restorer.retryPendingRestores();
            assertThat(registry.getRegistered("echo")).isEmpty();
            verify(first).onRemove("echo");

            restorer.retryPendingRestores();
            assertThat(registry.getRegistered("echo")).isPresent();
        }
    }

    /**
     * A delete that tore the deployment down, could not commit, and could not rebuild it leaves the
     * function unavailable too. Rebuilding it behind the operator's back would undo their delete:
     * that one waits for the delete to be retried.
     */
    @Test
    void aDeleteThatCouldNotRebuildTheDeploymentIsLeftToTheOperator() {
        FunctionServiceTest.ControllableCatalog catalog = catalog();
        FunctionRegistry registry = new FunctionRegistry(catalog);
        registry.put(managed("echo"));
        doNothing().when(provider).deprovision("echo");
        when(provider.reconcile(any(), anyInt(), anyMap()))
                .thenThrow(new IllegalStateException("rebuild failed"))
                .thenReturn(RECONCILED);
        FunctionService service = service(registry);
        catalog.failSaves(true);
        assertThatThrownBy(() -> service.remove("echo")).hasMessage("catalog failure");
        catalog.failSaves(false);
        assertThat(registry.applicationState().isUnavailable("echo")).isTrue();

        try (FunctionCatalogRestorer restorer = RegistryFixtures.restorer(registry, resolver, List.of())) {
            restorer.retryPendingRestores();
        }

        verify(provider, times(1)).reconcile(any(), anyInt(), anyMap());
        assertThat(registry.getRegistered("echo")).isEmpty();
    }

    private FunctionServiceTest.ControllableCatalog catalog() {
        return new FunctionServiceTest.ControllableCatalog(tempDir.resolve("functions.json"));
    }

    private FunctionService service(FunctionRegistry registry) {
        return RegistryFixtures.functionService(registry,
                new FunctionDefaults(1_000, 1, 1, 0), _ -> { }, List.of(), resolver);
    }

    private static ManagedDeploymentProvider provider() {
        ManagedDeploymentProvider provider = mock(ManagedDeploymentProvider.class);
        when(provider.backendId()).thenReturn("k8s");
        return provider;
    }

    private static RegisteredFunction managed(String name) {
        FunctionSpec spec = new FunctionSpec(name, "img:latest", List.of(), Map.of(), null,
                1_000, 1, 1, 0, "http://echo/invoke", ExecutionMode.DEPLOYMENT, null, null, null, null);
        return new RegisteredFunction(spec, new DeploymentMetadata(ExecutionMode.DEPLOYMENT,
                ExecutionMode.DEPLOYMENT, "k8s", null, "http://echo/invoke", Map.of("deployment", name)))
                .withDesiredReplicas(1);
    }
}
