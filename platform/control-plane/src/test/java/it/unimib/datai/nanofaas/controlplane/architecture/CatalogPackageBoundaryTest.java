package it.unimib.datai.nanofaas.controlplane.architecture;

import com.tngtech.archunit.core.importer.ClassFileImporter;
import it.unimib.datai.nanofaas.controlplane.registry.catalog.fixture.ForbiddenCatalogFileDependency;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Modifier;

import static org.assertj.core.api.Assertions.assertThat;

class CatalogPackageBoundaryTest {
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
}
