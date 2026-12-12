package it.unimib.datai.nanofaas.cli;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class ForecastCommandTest {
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
    void traceGetPrintsJsonAndUsesExactEndpoint() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("{\"revision\":3,\"entryCount\":12,\"nodeId\":\"n1\"}"));

        int exitCode = NanofaasCli.commandLine().execute("--endpoint", server.url("/gateway/").toString(),
                "forecast", "trace", "get");

        assertThat(exitCode).isZero();
        assertThat(out.toString()).contains("\"revision\" : 3", "\"entryCount\" : 12");
        assertThat(err.size()).isZero();
        RecordedRequest request = server.takeRequest();
        assertThat(request.getMethod()).isEqualTo("GET");
        assertThat(request.getPath()).isEqualTo("/gateway/v1/admin/forecasting/trace");
        assertThat(request.getBodySize()).isZero();
    }

    @Test
    void traceReplaceUploadsFileAndExpectedRevision(@TempDir Path tempDir) throws Exception {
        String trace = "{\"schemaVersion\":1,\"nodeId\":\"n1\",\"revision\":7,\"provider\":\"oracle\","
                + "\"producedAt\":\"2026-12-12T10:00:00Z\",\"entries\":[]}";
        Path file = tempDir.resolve("trace.json");
        Files.writeString(file, trace);
        server.enqueue(new MockResponse().setResponseCode(200).addHeader("Content-Type", "application/json")
                .setBody("{\"revision\":8,\"entryCount\":0}"));

        int exitCode = NanofaasCli.commandLine().execute("--endpoint", server.url("/").toString(),
                "forecast", "trace", "replace", "--revision", "7", file.toString());

        assertThat(exitCode).isZero();
        assertThat(out.toString()).contains("\"revision\" : 8");
        RecordedRequest request = server.takeRequest();
        assertThat(request.getMethod()).isEqualTo("PUT");
        assertThat(request.getPath()).isEqualTo("/v1/admin/forecasting/trace");
        assertThat(request.getHeader("If-Match")).isEqualTo("7");
        assertThat(request.getHeader("Content-Type")).startsWith("application/json");
        assertThat(request.getBody().readUtf8()).isEqualTo(trace);
    }

    @Test
    void traceReplaceRequiresRevisionWithoutMakingRequest(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("trace.json");
        Files.writeString(file, "{}");

        int exitCode = NanofaasCli.commandLine().execute("--endpoint", server.url("/").toString(),
                "forecast", "trace", "replace", file.toString());

        assertThat(exitCode).isEqualTo(2);
        assertThat(err.toString()).contains("--revision");
        assertThat(server.getRequestCount()).isZero();
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 409, 413})
    void traceReplacePreservesApiErrorStatusAndBody(int status, @TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("trace.json");
        Files.writeString(file, "{}");
        String message = "forecast API error " + status;
        server.enqueue(new MockResponse().setResponseCode(status).setBody(message));

        int exitCode = NanofaasCli.commandLine().execute("--endpoint", server.url("/").toString(),
                "forecast", "trace", "replace", "--revision", "4", file.toString());

        assertThat(exitCode).isEqualTo(1);
        assertThat(err.toString()).contains("HTTP " + status, message);
        RecordedRequest request = server.takeRequest();
        assertThat(request.getMethod()).isEqualTo("PUT");
        assertThat(request.getHeader("If-Match")).isEqualTo("4");
    }

    @Test
    void rejectsNonObjectTraceWithoutSendingIt(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("trace.json");
        Files.writeString(file, "[]");
        server.enqueue(new MockResponse().setBody("{}"));
        int exitCode = NanofaasCli.commandLine().execute("--endpoint", server.url("/").toString(),
                "forecast", "trace", "replace", "--revision", "0", file.toString());
        assertThat(exitCode).isEqualTo(1);
        assertThat(server.getRequestCount()).isZero();
    }

    @Test
    void forecastingHelpWorksOffline() {
        int exitCode = NanofaasCli.commandLine().execute("forecast", "trace", "--help");

        assertThat(exitCode).isZero();
        assertThat(out.toString()).contains("get", "replace");
        assertThat(server.getRequestCount()).isZero();
    }
}
