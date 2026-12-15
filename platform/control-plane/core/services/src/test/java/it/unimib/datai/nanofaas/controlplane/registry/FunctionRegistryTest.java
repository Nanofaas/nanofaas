package it.unimib.datai.nanofaas.controlplane.registry;

import it.unimib.datai.nanofaas.common.model.ExecutionMode;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.controlplaneapi.deployment.ManagedDeploymentTarget;
import it.unimib.datai.nanofaas.controlplaneapi.registry.DeploymentMetadata;
import it.unimib.datai.nanofaas.controlplaneapi.registry.RegisteredFunction;
import org.junit.jupiter.api.Test;

import java.util.Collection;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FunctionRegistryTest {
    @Test
    void restoredManagedRecordStaysHiddenUntilPublishedDurably() {
        RegisteredFunction managed = new RegisteredFunction(spec("managed", ExecutionMode.DEPLOYMENT),
                new DeploymentMetadata(ExecutionMode.DEPLOYMENT, ExecutionMode.DEPLOYMENT, "recorded-backend", null));
        RegisteredFunction local = RegisteredFunction.nonManaged(spec("local", ExecutionMode.EXTERNAL));
        var storage = new InMemoryCatalog(List.of(managed, local));
        var registry = new FunctionRegistry(storage);

        assertEquals(List.of(local), registry.listRegistered());
        assertEquals(managed, registry.listRegisteredForRecovery().stream()
                .filter(function -> function.name().equals("managed")).findFirst().orElseThrow());
        storage.rejectWrites = true;
        RegisteredFunction reconciled = managed.withDesiredReplicas(0);

        assertThrows(IllegalStateException.class, () -> registry.publishRestored(reconciled));
        assertTrue(registry.getRegistered("managed").isEmpty());

        storage.rejectWrites = false;
        registry.publishRestored(reconciled);

        assertEquals(reconciled, registry.getRegistered("managed").orElseThrow());
        assertEquals(new ManagedDeploymentTarget("managed", "recorded-backend"),
                registry.getRegistered("managed").orElseThrow().managedDeploymentTarget().orElseThrow());
        assertTrue(storage.load().contains(reconciled));
    }

    private static FunctionSpec spec(String name, ExecutionMode mode) {
        return new FunctionSpec(name, "example:latest", List.of(), Map.of(), null,
                1_000, 1, 1, 0, null, mode, null, null, null);
    }

    private static final class InMemoryCatalog implements FunctionCatalogStorage {
        private List<RegisteredFunction> records;
        private boolean rejectWrites;

        private InMemoryCatalog(List<RegisteredFunction> records) {
            this.records = records;
        }

        @Override
        public Collection<RegisteredFunction> load() {
            return records;
        }

        @Override
        public void save(Collection<RegisteredFunction> functions) {
            if (rejectWrites) {
                throw new IllegalStateException("catalog unavailable");
            }
            records = List.copyOf(functions);
        }
    }
}
