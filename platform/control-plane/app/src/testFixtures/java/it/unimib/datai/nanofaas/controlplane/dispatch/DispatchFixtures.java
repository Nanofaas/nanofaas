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

    public static DispatcherRouter router(ExternalDispatcher external) {
        return new DispatcherRouter(external, RegistryFixtures.coordinator(
                new DeploymentProviderResolver(List.of(), new DeploymentProperties(null)),
                RegistryFixtures.registry(), new FunctionOperationLocks()));
    }
}
