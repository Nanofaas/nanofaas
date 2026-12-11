package it.unimib.datai.nanofaas.controlplane.registry;

import it.unimib.datai.nanofaas.controlplaneapi.registry.FunctionRegistrationListener;
import it.unimib.datai.nanofaas.deploymentproviderapi.ImageValidator;
import it.unimib.datai.nanofaas.controlplane.capacity.FunctionCapacityRegistry;
import it.unimib.datai.nanofaas.controlplane.deployment.DeploymentProviderResolver;
import it.unimib.datai.nanofaas.controlplane.deployment.ReplicaStatusSnapshot;
import it.unimib.datai.nanofaas.controlplane.execution.ExecutionFixtures;

import jakarta.validation.Validation;
import jakarta.validation.Validator;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.InstantSource;
import java.util.List;

/**
 * Builds the function service and its coordinator through their production constructors, filling
 * in for tests what the application context always provides: an open restore gate, the default
 * execution lifetime and a coordinator.
 */
public final class RegistryFixtures {
    /** The execution store's default max-lifetime, which registration checks attempt budgets against. */
    public static final Duration MAX_LIFETIME = ExecutionFixtures.defaults().maxLifetime();

    private RegistryFixtures() {
    }

    /** The production default for retrying a function whose startup reconcile failed. */
    public static final Duration RESTORE_RETRY_INTERVAL = Duration.ofSeconds(30);

    private static final Validator VALIDATOR = Validation.buildDefaultValidatorFactory().getValidator();

    public static FunctionCatalogProperties catalogProperties(Path path) {
        return new FunctionCatalogProperties(path, RESTORE_RETRY_INTERVAL);
    }

    /** The production catalog over {@code path}. */
    public static FunctionCatalog catalog(Path path) {
        return new FunctionCatalog(catalogProperties(path), new ObjectMapper(), VALIDATOR);
    }

    /**
     * A registry over a catalog file of its own, for a test that does not look at what is persisted:
     * the directory is created for it and removed when the test JVM exits.
     */
    public static FunctionRegistry registry() {
        try {
            Path directory = Files.createTempDirectory("nanofaas-catalog-");
            Path file = directory.resolve("functions.json");
            directory.toFile().deleteOnExit(); // registered first, so deleted after the file
            file.toFile().deleteOnExit();
            return new FunctionRegistry(catalog(file));
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    static FunctionCatalogRestorer restorer(FunctionRegistry registry, DeploymentProviderResolver resolver,
                                            List<FunctionRegistrationListener> listeners) {
        return restorer(registry, resolver, listeners, openGate(), RESTORE_RETRY_INTERVAL);
    }

    static FunctionCatalogRestorer restorer(FunctionRegistry registry, DeploymentProviderResolver resolver,
                                            List<FunctionRegistrationListener> listeners, Duration retryInterval) {
        return restorer(registry, resolver, listeners, openGate(), retryInterval);
    }

    static FunctionCatalogRestorer restorer(FunctionRegistry registry, DeploymentProviderResolver resolver,
                                            List<FunctionRegistrationListener> listeners, FunctionRestoreGate gate) {
        return restorer(registry, resolver, listeners, gate, RESTORE_RETRY_INTERVAL);
    }

    private static FunctionCatalogRestorer restorer(FunctionRegistry registry, DeploymentProviderResolver resolver,
                                                    List<FunctionRegistrationListener> listeners,
                                                    FunctionRestoreGate gate, Duration retryInterval) {
        return new FunctionCatalogRestorer(registry, resolver, listeners, gate, new FunctionOperationLocks(),
                new FunctionCatalogProperties(Path.of("unused"), retryInterval));
    }

    /** A restore gate already open, as it is once the catalog restorer has run. */
    public static FunctionRestoreGate openGate() {
        FunctionRestoreGate gate = new FunctionRestoreGate();
        gate.markReady();
        return gate;
    }

    /**
     * A coordinator on a capacity registry of its own, for a test that does not share one with the
     * code under test. Its replica readings come from a snapshot owning no refresh pool, so there is
     * nothing to close.
     */
    public static ManagedDeploymentCoordinator coordinator(DeploymentProviderResolver resolver,
                                                           FunctionRegistry registry,
                                                           FunctionOperationLocks locks) {
        return new ManagedDeploymentCoordinator(resolver, registry, locks, new FunctionCapacityRegistry(),
                ReplicaStatusSnapshot.withoutRefreshCapacity(InstantSource.system()));
    }

    public static FunctionService functionService(FunctionRegistry registry, FunctionDefaults defaults,
                                                  ImageValidator imageValidator,
                                                  List<FunctionRegistrationListener> listeners,
                                                  DeploymentProviderResolver resolver) {
        FunctionOperationLocks locks = new FunctionOperationLocks();
        return functionService(registry, defaults, imageValidator, listeners, resolver, locks,
                coordinator(resolver, registry, locks));
    }

    public static FunctionService functionService(FunctionRegistry registry, FunctionDefaults defaults,
                                                  ImageValidator imageValidator,
                                                  List<FunctionRegistrationListener> listeners,
                                                  DeploymentProviderResolver resolver,
                                                  FunctionOperationLocks locks,
                                                  ManagedDeploymentCoordinator coordinator) {
        return new FunctionService(registry, defaults, imageValidator, listeners, resolver, locks,
                coordinator, openGate(), MAX_LIFETIME);
    }
}
