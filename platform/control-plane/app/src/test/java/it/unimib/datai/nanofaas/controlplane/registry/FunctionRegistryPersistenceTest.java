package it.unimib.datai.nanofaas.controlplane.registry;

import it.unimib.datai.nanofaas.controlplaneapi.registry.DeploymentMetadata;
import it.unimib.datai.nanofaas.controlplaneapi.registry.RegisteredFunction;
import it.unimib.datai.nanofaas.common.model.ExecutionMode;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.common.model.ScalingConfig;
import it.unimib.datai.nanofaas.common.model.ScalingStrategy;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;

class FunctionRegistryPersistenceTest {
    @TempDir
    Path tempDir;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

    @Test
    void constructorRestoresCatalogSnapshot() {
        FunctionCatalog catalog = catalog("functions.json");
        catalog.save(List.of(RegisteredFunction.nonManaged(spec("saved", ExecutionMode.EXTERNAL, null))));

        assertEquals("saved", new FunctionRegistry(catalog).get("saved").orElseThrow().name());
    }

    @Test
    void retiredAndTestModesNeverReplaceTheCatalog() throws Exception {
        Path path = tempDir.resolve("functions.json");
        for (String mode : List.of("LOCAL", "ECHO")) {
            String snapshot = """
                    {"schemaVersion":1,"functions":[
                      {"spec":{"name":"keep","image":"image","executionMode":"EXTERNAL","endpointUrl":"http://worker/invoke"}},
                      {"spec":{"name":"old","image":"image","executionMode":"%s"}}
                    ]}
                    """.formatted(mode);
            Files.writeString(path, snapshot);
            FunctionCatalog catalog = catalog("functions.json");
            var failure = assertThrows(IllegalStateException.class, catalog::load);
            assertTrue(failure.getCause().getMessage().contains(mode));
            assertEquals(snapshot, Files.readString(path));
        }
    }

    @Test
    void failedSaveDoesNotPublishMutation() {
        FunctionServiceTest.ControllableCatalog failingCatalog =
                new FunctionServiceTest.ControllableCatalog(tempDir.resolve("functions.json"));
        failingCatalog.failSaves(true);
        FunctionRegistry registry = new FunctionRegistry(failingCatalog);

        RegisteredFunction lost = RegisteredFunction.nonManaged(spec("lost", ExecutionMode.EXTERNAL, null));
        assertThrows(IllegalStateException.class, () -> registry.put(lost));
        assertTrue(registry.get("lost").isEmpty());
    }

    @Test
    void mutationsSurviveRestartIncludingReplacementAndRemoval() {
        FunctionCatalog catalog = catalog("functions.json");
        FunctionRegistry registry = new FunctionRegistry(catalog);
        RegisteredFunction first = RegisteredFunction.nonManaged(spec("fn", ExecutionMode.EXTERNAL, null));
        RegisteredFunction replacement = RegisteredFunction.nonManaged(new FunctionSpec("fn", "other:latest", List.of(),
                java.util.Map.of(), null, 1000, 1, 1, 0, null, ExecutionMode.EXTERNAL, null, null, null));

        assertNull(registry.put(first));
        assertEquals(first, registry.put(replacement));
        assertEquals(replacement, new FunctionRegistry(catalog).getRegistered("fn").orElseThrow());
        assertEquals(replacement, registry.removeRegistered("fn"));
        assertTrue(new FunctionRegistry(catalog).get("fn").isEmpty());
    }

    @Test
    void managedDesiredReplicasDefaultsAndPersistsZeroWhileNonManagedIsNull() {
        FunctionCatalog catalog = catalog("functions.json");
        FunctionRegistry registry = new FunctionRegistry(catalog);
        RegisteredFunction managed = new RegisteredFunction(spec("managed", ExecutionMode.DEPLOYMENT,
                new ScalingConfig(ScalingStrategy.INTERNAL, 2, 5, List.of())),
                new DeploymentMetadata(ExecutionMode.DEPLOYMENT, ExecutionMode.DEPLOYMENT, "k8s", null));

        assertEquals(2, managed.desiredReplicas());
        assertEquals(0, managed.withDesiredReplicas(0).desiredReplicas());
        assertNull(RegisteredFunction.nonManaged(spec("local", ExecutionMode.EXTERNAL, null)).desiredReplicas());
        registry.put(managed.withDesiredReplicas(0));
        assertEquals(0, new FunctionRegistry(catalog).listRegisteredForRecovery().iterator().next().desiredReplicas());
    }

    @Test
    void unrelatedCommitRetainsDetachedFunctionForRecoveryAndRollback() {
        FunctionCatalog catalog = catalog("functions.json");
        FunctionRegistry registry = new FunctionRegistry(catalog);
        registry.put(RegisteredFunction.nonManaged(spec("a", ExecutionMode.EXTERNAL, null)));
        RegisteredFunction detached = registry.detach("a");
        assertTrue(registry.get("a").isEmpty());

        registry.put(RegisteredFunction.nonManaged(spec("b", ExecutionMode.EXTERNAL, null)));
        assertEquals(java.util.Set.of("a", "b"), new FunctionRegistry(catalog).listRegisteredForRecovery()
                .stream().map(RegisteredFunction::name).collect(java.util.stream.Collectors.toSet()));

        registry.restoreDetached(detached);
        assertTrue(registry.get("a").isPresent());
        assertTrue(new FunctionRegistry(catalog).get("a").isPresent());
    }

    @Test
    void committingOneRemovalRetainsOtherDetachedRecoveryRecords() {
        FunctionCatalog catalog = catalog("functions.json");
        FunctionRegistry registry = new FunctionRegistry(catalog);
        registry.put(RegisteredFunction.nonManaged(spec("a", ExecutionMode.EXTERNAL, null)));
        registry.put(RegisteredFunction.nonManaged(spec("b", ExecutionMode.EXTERNAL, null)));
        registry.detach("a");
        RegisteredFunction b = registry.detach("b");

        registry.removeRegistered("a");
        assertEquals(List.of("b"), new FunctionRegistry(catalog).listRegisteredForRecovery()
                .stream().map(RegisteredFunction::name).toList());
        assertTrue(registry.get("b").isEmpty());
        registry.restoreDetached(b);
        assertTrue(registry.get("b").isPresent());
        registry.removeRegistered("b");
        assertTrue(new FunctionRegistry(catalog).listRegisteredForRecovery().isEmpty());
    }

    @Test
    void failedRemovalCommitRetainsRecoveryAndAllowsMemoryRollback() {
        FunctionServiceTest.ControllableCatalog catalog =
                new FunctionServiceTest.ControllableCatalog(tempDir.resolve("functions.json"));
        FunctionRegistry registry = new FunctionRegistry(catalog);
        registry.put(RegisteredFunction.nonManaged(spec("a", ExecutionMode.EXTERNAL, null)));
        RegisteredFunction a = registry.detach("a");
        catalog.failSaves(true);

        assertThrows(IllegalStateException.class, () -> registry.removeRegistered("a"));
        assertEquals(List.of("a"), registry.listRegisteredForRecovery().stream().map(RegisteredFunction::name).toList());
        registry.restoreDetached(a);
        catalog.failSaves(false);
        assertTrue(registry.get("a").isPresent());
        assertTrue(new FunctionRegistry(catalog).get("a").isPresent());
    }

    private FunctionCatalog catalog(String name) {
        return new FunctionCatalog(RegistryFixtures.catalogProperties(tempDir.resolve(name)), objectMapper, validator);
    }

    private static FunctionSpec spec(String name, ExecutionMode mode, ScalingConfig scaling) {
        return new FunctionSpec(name, "example:latest", List.of(), java.util.Map.of(), null,
                1000, 1, 1, 0, null, mode, null, null, scaling, null);
    }
}
