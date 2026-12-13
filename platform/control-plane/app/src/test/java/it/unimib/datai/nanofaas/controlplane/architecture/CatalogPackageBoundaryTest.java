package it.unimib.datai.nanofaas.controlplane.architecture;

import com.tngtech.archunit.core.importer.ClassFileImporter;
import it.unimib.datai.nanofaas.controlplane.registry.FunctionCatalog;
import it.unimib.datai.nanofaas.controlplane.registry.FunctionRegistry;
import it.unimib.datai.nanofaas.controlplane.registry.catalog.FunctionCatalogCodec;
import it.unimib.datai.nanofaas.controlplane.registry.catalog.FunctionCatalogRecords;
import it.unimib.datai.nanofaas.controlplane.registry.catalog.fixture.ForbiddenCatalogFileDependency;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Modifier;
import java.net.URI;

import static org.assertj.core.api.Assertions.assertThat;

class CatalogPackageBoundaryTest {
    @Test
    void functionRegistryIsOutsideTheApplicationArtifact() {
        assertThat(CoreArchitectureTest.isCoreSource(sourceOf(FunctionRegistry.class))).isFalse();
        assertThat(CoreArchitectureTest.isCoreServicesSource(sourceOf(FunctionCatalogRecords.class))).isTrue();
        assertThat(CoreArchitectureTest.isCoreSource(sourceOf(FunctionCatalog.class))).isTrue();
        assertThat(CoreArchitectureTest.isCoreSource(sourceOf(FunctionCatalogCodec.class))).isTrue();
    }

    @Test
    void snapshotIsPrivateToTheCodecPackage() throws ClassNotFoundException {
        var snapshot = Class.forName(
                "it.unimib.datai.nanofaas.controlplane.registry.catalog.FunctionCatalogSnapshot");
        assertThat(snapshot.isRecord()).isTrue();
        assertThat(Modifier.isPublic(snapshot.getModifiers())).isFalse();
    }

    @Test
    void codecDependencyOnFilesystemIsRejected() {
        var classes = new ClassFileImporter().importClasses(ForbiddenCatalogFileDependency.class);
        var result = CoreArchitectureTest.catalog_codec_does_not_depend_on_storage_or_orchestration.evaluate(classes);
        assertThat(result.hasViolation()).isTrue();
        assertThat(result.getFailureReport().toString()).contains("java.nio.file.Path");
    }

    private static URI sourceOf(Class<?> type) {
        return URI.create(type.getResource("/" + type.getName().replace('.', '/') + ".class").toExternalForm());
    }
}
