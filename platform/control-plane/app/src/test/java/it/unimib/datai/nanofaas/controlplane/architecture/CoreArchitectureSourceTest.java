package it.unimib.datai.nanofaas.controlplane.architecture;

import it.unimib.datai.nanofaas.controlplane.api.FunctionController;
import it.unimib.datai.nanofaas.controlplane.execution.ExecutionRecord;
import it.unimib.datai.nanofaas.controlplaneapi.registry.FunctionCatalogView;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.URI;

import static org.assertj.core.api.Assertions.assertThat;

class CoreArchitectureSourceTest {

    @Test
    void controlPlaneLayoutResolvesFromProjectDir() {
        var app = java.nio.file.Path.of("").toAbsolutePath().normalize();
        assertThat(app.endsWith("platform/control-plane/app")).isTrue();
        var core = app.resolveSibling("core");
        for (String project : java.util.List.of("api", "deployment-api", "services",
                "execution-runtime", "execution-runtime/api")) {
            assertThat(core.resolve(project).resolve("build.gradle")).isRegularFile();
        }
    }

    @ParameterizedTest
    @CsvSource({
            "file:/repo/platform/control-plane/app/build/classes/java/main/a/B.class, file:/repo/platform/control-plane/app/build/classes/java/main/, true",
            "file:/repo/platform/control-plane/core/api/build/classes/java/main/a/B.class, file:/repo/platform/control-plane/core/api/build/classes/java/main/, true",
            "file:/repo/platform/control-plane/core/api/build/classes/java/main/a/B.class, file:/repo/platform/control-plane/app/build/classes/java/main/, false",
            "file:/repo%20copy/core/a/B.class, file:/repo%20copy/core/, true",
            "jar:file:/repo%20copy/spi.jar!/a/B.class, file:/repo%20copy/spi.jar, true",
            "jar:file:/repo/runtime.jar!/a/B.class, file:/repo/runtime.jar, true",
            "file:/repo/core-extra/a/B.class, file:/repo/core/, false",
            "jar:file:/repo/other.jar!/a/B.class, file:/repo/spi.jar, false",
            "jar:file:/repo/spi.jar-extra!/a/B.class, file:/repo/spi.jar, false",
            "file:/repo/core/../other/a/B.class, file:/repo/core/, false"
    })
    void recognizesOnlyClassesInsideTheCodeSource(String source, String owner, boolean expected) {
        assertThat(CoreArchitectureTest.isFromCodeSource(URI.create(source), URI.create(owner)))
                .isEqualTo(expected);
    }

    @Test
    void rejectsMissingLocations() {
        assertThat(CoreArchitectureTest.isFromCodeSource(null, URI.create("file:/repo/core/"))).isFalse();
        assertThat(CoreArchitectureTest.isFromCodeSource(URI.create("file:/repo/core/a/B.class"), null)).isFalse();
    }

    @Test
    void theRealClassSourcesBelongToExactlyOneArtifact() throws Exception {
        URI core = sourceOf(FunctionController.class);
        URI contract = sourceOf(FunctionCatalogView.class);
        URI runtime = sourceOf(ExecutionRecord.class);

        assertThat(CoreArchitectureTest.isCoreSource(core)).isTrue();
        assertThat(CoreArchitectureTest.isContractSource(contract)).isTrue();
        assertThat(CoreArchitectureTest.isRuntimeSource(runtime)).isTrue();
        assertThat(CoreArchitectureTest.isCoreSource(contract)).isFalse();
        assertThat(CoreArchitectureTest.isCoreSource(runtime)).isFalse();
        assertThat(CoreArchitectureTest.isContractSource(core)).isFalse();
        assertThat(CoreArchitectureTest.isContractSource(runtime)).isFalse();
        assertThat(CoreArchitectureTest.isRuntimeSource(core)).isFalse();
        assertThat(CoreArchitectureTest.isRuntimeSource(contract)).isFalse();
    }

    private static URI sourceOf(Class<?> type) throws Exception {
        return type.getResource("/" + type.getName().replace('.', '/') + ".class").toURI();
    }
}
