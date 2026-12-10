package it.unimib.datai.nanofaas.controlplane.architecture;

import com.tngtech.archunit.core.importer.ClassFileImporter;
import it.unimib.datai.nanofaas.controlplane.json.RawJsonReader;
import it.unimib.datai.nanofaas.controlplane.json.fixture.ForbiddenJsonApiDependency;
import org.junit.jupiter.api.Test;
import tools.jackson.core.JsonGenerator;
import tools.jackson.core.JsonParser;

import java.lang.reflect.Modifier;

import static org.assertj.core.api.Assertions.assertThat;

class JsonPackageBoundaryTest {
    private static final int ACCESS_MODIFIERS = Modifier.PUBLIC | Modifier.PROTECTED | Modifier.PRIVATE;

    @Test
    void parserInternalsArePackagePrivate() throws NoSuchMethodException {
        assertThat(RawJsonReader.class.getDeclaredMethod("slice", JsonParser.class, byte[].class)
                .getModifiers()).satisfies(modifiers ->
                        assertThat(modifiers & ACCESS_MODIFIERS).isZero());
        assertThat(RawJsonReader.class.getDeclaredMethod("shape", JsonParser.class, JsonGenerator.class)
                .getModifiers()).satisfies(modifiers ->
                        assertThat(modifiers & ACCESS_MODIFIERS).isZero());
    }

    @Test
    void orchestrationDependencyIsRejected() {
        var classes = new ClassFileImporter().importClasses(ForbiddenJsonApiDependency.class);
        var result = CoreArchitectureTest.raw_json_does_not_depend_on_control_plane_orchestration.evaluate(classes);
        assertThat(result.hasViolation()).isTrue();
        assertThat(result.getFailureReport().toString()).contains("InvocationController");
    }
}
