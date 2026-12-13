package it.unimib.datai.nanofaas.modules.k8s.api;

import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.deploymentproviderapi.ManagedDeploymentProvider;
import it.unimib.datai.nanofaas.deploymentproviderapi.ProvisionResult;
import it.unimib.datai.nanofaas.deploymentproviderapi.ReplicaStatus;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ManagedDeploymentProviderContractTest {

    @Test
    void defaultReplicaStatusUsesReadyCountWhenProviderHasNoSeparateDesiredCount() {
        ManagedDeploymentProvider provider = new ReadyOnlyProvider(3);

        assertEquals(new ReplicaStatus(3, 3), provider.getReplicaStatus("echo"));
    }

    private record ReadyOnlyProvider(int ready) implements ManagedDeploymentProvider {
        @Override public String backendId() { return "test"; }
        @Override public boolean isAvailable() { return true; }
        @Override public boolean supports(FunctionSpec spec) { return true; }
        @Override public ProvisionResult provision(FunctionSpec spec) { return null; }
        @Override public ProvisionResult reconcile(FunctionSpec spec, int desiredReplicas, Map<String, String> objects) { return null; }
        @Override public void deprovision(String functionName) { }
        @Override public void setReplicas(String functionName, int replicas) { }
        @Override public int getReadyReplicas(String functionName) { return ready; }
    }
}
