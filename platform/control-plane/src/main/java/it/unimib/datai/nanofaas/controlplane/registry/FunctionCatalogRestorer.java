package it.unimib.datai.nanofaas.controlplane.registry;

import it.unimib.datai.nanofaas.controlplaneapi.registry.FunctionRegistrationListener;
import it.unimib.datai.nanofaas.controlplaneapi.registry.RegisteredFunction;
import it.unimib.datai.nanofaas.controlplane.deployment.DeploymentProviderResolver;
import it.unimib.datai.nanofaas.deploymentproviderapi.ManagedDeploymentProvider;
import it.unimib.datai.nanofaas.controlplaneapi.deployment.ManagedDeploymentTarget;
import it.unimib.datai.nanofaas.deploymentproviderapi.ProvisionResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Restores the persisted catalog before Spring Boot publishes readiness. Each managed function is
 * reconciled against its exact recorded backend and replica target, the refreshed records replace the
 * catalog in one durable write, and only successfully reconciled functions replay their registration
 * listeners. A failed function keeps its durable recovery record but remains explicitly unavailable,
 * and is retried every {@code nanofaas.registry.restore-retry-interval} until its reconcile succeeds
 * or it is deleted. Listener or final persistence failures propagate out of
 * {@link #run(ApplicationArguments)}.
 */
@Component
final class FunctionCatalogRestorer implements ApplicationRunner, AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(FunctionCatalogRestorer.class);

    private final FunctionRegistry registry;
    private final DeploymentProviderResolver resolver;
    private final List<FunctionRegistrationListener> listeners;
    private final FunctionRestoreGate gate;
    private final FunctionOperationLocks locks;
    private final Duration retryInterval;
    private ScheduledExecutorService retries;

    @Autowired
    FunctionCatalogRestorer(FunctionRegistry registry,
                            DeploymentProviderResolver resolver,
                            @Autowired(required = false) List<FunctionRegistrationListener> listeners,
                            FunctionRestoreGate gate,
                            FunctionOperationLocks locks,
                            FunctionCatalogProperties properties) {
        this.registry = registry;
        this.resolver = resolver;
        this.listeners = listeners == null ? List.of() : listeners;
        this.gate = gate;
        this.locks = locks;
        this.retryInterval = properties.restoreRetryInterval();
    }

    @Override
    public void run(ApplicationArguments arguments) {
        FunctionApplicationState applicationState = registry.applicationState();
        List<RegisteredFunction> restored = new ArrayList<>();
        List<RegisteredFunction> available = new ArrayList<>();
        for (RegisteredFunction function : registry.listRegisteredForRecovery().stream()
                .sorted(Comparator.comparing(RegisteredFunction::name)).toList()) {
            try {
                RegisteredFunction reconciled = reconcileIfManaged(function);
                restored.add(reconciled);
                available.add(reconciled);
            } catch (RuntimeException failure) {
                // Degrade per-function: a transient backend failure must not block startup.
                // Keep the persisted record (unreconciled) so it is not dropped from the catalog.
                log.warn("Function '{}' stays unavailable until its reconcile succeeds: {}",
                        function.name(), failure.getMessage());
                restored.add(function);
                applicationState.markRestorePending(function.name(), failure.getMessage());
            }
        }
        registry.replaceAllAfterRestore(restored, available);
        for (RegisteredFunction function : available) {
            for (FunctionRegistrationListener listener : listeners) {
                listener.onRegister(function.spec());
            }
        }
        gate.markReady();
        if (restored.size() > available.size()) {
            scheduleRetries();
        }
    }

    /**
     * One pass over the functions whose restore failed. Each is retried under its operation lock, so
     * a delete running meanwhile either finishes first, and the function is no longer pending, or
     * waits for this attempt.
     */
    void retryPendingRestores() {
        for (String name : registry.applicationState().restorePendingNames()) {
            try {
                locks.withLock(name, () -> retryRestore(name));
            } catch (RuntimeException failure) {
                log.debug("Function '{}' is still unavailable: {}", name, failure.getMessage());
            }
        }
    }

    private void retryRestore(String name) {
        if (!registry.applicationState().isRestorePending(name)) {
            return; // deleted, or held for a pending removal, meanwhile
        }
        RegisteredFunction function = registry.listRegisteredForRecovery().stream()
                .filter(candidate -> candidate.name().equals(name))
                .findFirst().orElseThrow();
        RegisteredFunction reconciled = reconcileIfManaged(function);
        List<FunctionRegistrationListener> notified = new ArrayList<>();
        try {
            for (FunctionRegistrationListener listener : listeners) {
                listener.onRegister(reconciled.spec());
                notified.add(listener);
            }
            registry.publishRestored(reconciled);
        } catch (RuntimeException failure) {
            for (int i = notified.size() - 1; i >= 0; i--) {
                try {
                    notified.get(i).onRemove(name);
                } catch (RuntimeException rollback) {
                    failure.addSuppressed(rollback);
                }
            }
            throw failure;
        }
        log.info("Function '{}' restored: its reconcile succeeded on retry", name);
    }

    @SuppressWarnings("FutureReturnValueIgnored") // Shutting the executor down is what ends the task.
    private synchronized void scheduleRetries() {
        if (retries != null) {
            return;
        }
        // Created only once a restore failed: a clean start runs no thread for this.
        retries = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name("catalog-restore-retry").daemon().factory());
        long interval = retryInterval.toMillis();
        retries.scheduleWithFixedDelay(this::retryUntilNoneIsPending, interval, interval, TimeUnit.MILLISECONDS);
    }

    /** Only startup marks a restore pending, so once none is left the retries are over for good. */
    private void retryUntilNoneIsPending() {
        retryPendingRestores();
        if (registry.applicationState().restorePendingNames().isEmpty()) {
            close();
        }
    }

    @Override
    public synchronized void close() {
        if (retries != null) {
            retries.shutdownNow();
        }
    }

    private RegisteredFunction reconcileIfManaged(RegisteredFunction function) {
        ManagedDeploymentTarget target = function.managedDeploymentTarget().orElse(null);
        if (target == null) {
            return function;
        }
        ManagedDeploymentProvider provider = resolver.requireBackend(target.backendId());
        ProvisionResult result = provider.reconcile(
                function.spec(), function.desiredReplicas(), function.deploymentMetadata().deploymentObjects());
        return function.withProvisionResult(result);
    }
}
