package it.unimib.datai.nanofaas.controlplane.dispatch;

import it.unimib.datai.nanofaas.controlplane.deployment.DeploymentProperties;
import it.unimib.datai.nanofaas.controlplane.deployment.DeploymentProviderResolver;
import it.unimib.datai.nanofaas.controlplane.registry.FunctionOperationLocks;
import it.unimib.datai.nanofaas.controlplane.registry.RegistryFixtures;

import java.util.List;

/** Builds the dispatch router through its production constructor. */
public final class DispatchFixtures {
    private DispatchFixtures() {
    }

    /**
     * A router whose managed-deployment path has no provider behind it, for a test that dispatches
     * LOCAL or EXTERNAL functions: those never reach the coordinator.
     */
    public static DispatcherRouter router(LocalDispatcher local, ExternalDispatcher external) {
        return new DispatcherRouter(local, external, RegistryFixtures.coordinator(
                new DeploymentProviderResolver(List.of(), new DeploymentProperties(null)),
                RegistryFixtures.registry(), new FunctionOperationLocks()));
    }
}
