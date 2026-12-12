package it.unimib.datai.nanofaas.cli;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;

import static org.assertj.core.api.Assertions.assertThat;

class OffloadCommandTest {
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

    @ParameterizedTest
    @ValueSource(strings = {"/", "/gateway/"})
    void statusPrintsJsonAndRequestsExactEndpoint(String prefix) throws Exception {
        server.enqueue(new MockResponse().setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("{\"enabled\":true,\"status\":\"idle\"}"));

        int exitCode = NanofaasCli.commandLine().execute("--endpoint", server.url(prefix).toString(),
                "offload", "status");

        assertThat(exitCode).isZero();
        assertThat(out.toString()).contains("\"enabled\" : true", "\"status\" : \"idle\"");
        assertThat(err.size()).isZero();
        assertThat(server.getRequestCount()).isOne();
        RecordedRequest request = server.takeRequest();
        assertThat(request.getMethod()).isEqualTo("GET");
        assertThat(request.getPath()).isEqualTo(prefix + "v1/admin/offload/one-shot/status");
        assertThat(request.getBodySize()).isZero();
    }

    @Test
    void notFoundReportsClearUnavailableDiagnosticAndFails() {
        server.enqueue(new MockResponse().setResponseCode(404).setBody("not found"));

        int exitCode = NanofaasCli.commandLine().execute("--endpoint", server.url("/").toString(),
                "offload", "status");

        assertThat(exitCode).isEqualTo(1);
        assertThat(err.toString()).contains("One-shot offload status is unavailable");
        assertThat(out.size()).isZero();
    }
}
