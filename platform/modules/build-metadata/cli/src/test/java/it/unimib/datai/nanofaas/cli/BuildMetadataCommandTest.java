package it.unimib.datai.nanofaas.cli;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;

import static org.assertj.core.api.Assertions.assertThat;

@org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "cli.recipe", matches = "true")
class BuildMetadataCommandTest {
    private MockWebServer server;
    private ByteArrayOutputStream out;
    private ByteArrayOutputStream err;
    private PrintStream previousOut;
    private PrintStream previousErr;

    @BeforeEach
    void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
        out = new ByteArrayOutputStream();
        err = new ByteArrayOutputStream();
        previousOut = System.out;
        previousErr = System.err;
        System.setOut(new PrintStream(out));
        System.setErr(new PrintStream(err));
    }

    @AfterEach
    void tearDown() throws Exception {
        System.setOut(previousOut);
        System.setErr(previousErr);
        server.shutdown();
    }

    @Test
    void printsMetadataAndRequestsExactEndpoint() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("{\"version\":\"1.2.3\",\"revision\":\"abc123\"}"));

        int exitCode = NanofaasCli.commandLine().execute("--endpoint", server.url("/gateway/").toString(), "build-metadata");

        assertThat(exitCode).isZero();
        assertThat(out.toString()).contains("\"version\" : \"1.2.3\"", "\"revision\" : \"abc123\"");
        assertThat(err.size()).isZero();
        assertThat(server.getRequestCount()).isOne();
        RecordedRequest request = server.takeRequest();
        assertThat(request.getMethod()).isEqualTo("GET");
        assertThat(request.getPath()).isEqualTo("/gateway/modules/build-metadata");
        assertThat(request.getBodySize()).isZero();
    }

    @Test
    void serverErrorFailsWithDiagnostic() {
        server.enqueue(new MockResponse().setResponseCode(503).setBody("unavailable"));

        int exitCode = NanofaasCli.commandLine().execute("--endpoint", server.url("/").toString(), "build-metadata");

        assertThat(exitCode).isEqualTo(1);
        assertThat(err.toString()).contains("GET modules/build-metadata", "503");
        assertThat(out.size()).isZero();
    }

    @Test
    void helpPrintsUsageWithoutContactingServer() {
        int exitCode = NanofaasCli.commandLine().execute("build-metadata", "--help");

        assertThat(exitCode).isZero();
        assertThat(out.toString()).contains("Usage: nanofaas build-metadata", "Show control-plane build and runtime metadata");
        assertThat(server.getRequestCount()).isZero();
    }
}
