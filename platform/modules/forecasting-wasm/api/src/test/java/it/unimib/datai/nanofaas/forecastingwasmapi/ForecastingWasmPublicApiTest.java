package it.unimib.datai.nanofaas.forecastingwasmapi;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class ForecastingWasmPublicApiTest {

    @Test
    void moduleExportsNoJavaClasses() throws IOException {
        String configuredClassesDir = System.getProperty("apiClassesDir");
        assertNotNull(configuredClassesDir, "main API classes directory must be supplied by the Gradle test task");
        Path classesDir = Path.of(configuredClassesDir);

        if (Files.notExists(classesDir)) {
            return;
        }
        assertTrue(Files.isDirectory(classesDir), "main API output must be a directory when it exists");
        try (Stream<Path> files = Files.walk(classesDir)) {
            assertTrue(files.noneMatch(path -> path.toString().endsWith(".class")),
                    "forecasting-wasm intentionally has no public Java API");
        }
    }
}
