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
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.junit.jupiter.api.io.TempDir;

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
    private int execute(String... args) {
        var command = new java.util.ArrayList<>(java.util.List.of("--endpoint", server.url("/gateway/").toString()));
        command.addAll(java.util.List.of(args));
        return NanofaasCli.commandLine().execute(command.toArray(String[]::new));
    }

    @Test
    void profileDigestCoversTheExactUploadedBytes(@TempDir Path temp) throws Exception {
        Path file = Files.writeString(temp.resolve("profile.json"), "{ \"value\": 0.1234567890123456789 }\n");
        server.enqueue(new MockResponse().setBody("{\"revision\":4}"));
        assertThat(execute("offload", "profile", "a b", "--revision", "3", "-f", file.toString())).isZero();
        var request = server.takeRequest();
        assertThat(request.getPath()).isEqualTo("/gateway/v1/admin/offload/one-shot/profiles/a%20b");
        assertThat(request.getMethod()).isEqualTo("PUT");
        assertThat(request.getHeader("If-Match")).isEqualTo("3");
        byte[] bytes = Files.readAllBytes(file);
        assertThat(request.getBody().readByteArray()).isEqualTo(bytes);
        assertThat(request.getHeader("X-Content-SHA256"))
                .isEqualTo("sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
    }

    @Test
    void invalidArgumentsNeverReachTheServer(@TempDir Path temp) throws Exception {
        Path file = Files.writeString(temp.resolve("bad.json"), "{} {}");
        for (int i = 0; i < 6; i++) server.enqueue(new MockResponse().setBody("{}"));
        assertThat(execute("offload", "events", "1", "--limit", "1001")).isNotZero();
        assertThat(execute("offload", "events", "1", "--after", "-1")).isNotZero();
        assertThat(execute("offload", "config", "-f", file.toString())).isEqualTo(2);
        assertThat(execute("offload", "clock-health", "-f", file.toString())).isNotZero();
        assertThat(execute("offload", "session", "activate", "..", "3")).isNotZero();
        assertThat(execute("offload", "session", "activate", "a", "-1")).isNotZero();
        assertThat(server.getRequestCount()).isZero();
    }

    @Test
    void conflictPreservesResponseWithoutRetrying(@TempDir Path temp) throws Exception {
        var file = Files.writeString(temp.resolve("config.json"), "{}");
        server.enqueue(new MockResponse().setResponseCode(409).setBody("{\"error\":\"ONE_SHOT_CONFLICT\"}"));
        assertThat(execute("offload", "config", "--revision", "0", "-f", file.toString())).isOne();
        assertThat(err.toString()).contains("409", "ONE_SHOT_CONFLICT");
        assertThat(server.getRequestCount()).isOne();
    }

    @Test
    void failedActivationAndIncompleteDrainAreUnsuccessfulEvenOnHttp200() throws Exception {
        server.enqueue(new MockResponse().setBody("{\"status\":\"FAILED\",\"reason\":\"expired\"}"));
        assertThat(execute("offload", "session", "activate", "session 1", "5")).isOne();
        assertThat(out.toString()).contains("expired");
        assertThat(server.takeRequest().getPath()).endsWith("/sessions/session%201/epochs/5/activate");
        server.enqueue(new MockResponse().setBody("false"));
        assertThat(execute("offload", "drain-and-release")).isOne();
        assertThat(out.toString()).contains("false");
    }

    @Test
    void routingIsOptInAndGoesToStderrOnSuccessAndError() {
        for (int status : new int[]{200, 200, 502}) {
            server.enqueue(new MockResponse().setResponseCode(status)
                    .addHeader("X-NanoFaaS-Execution-Node", "edge-17")
                    .addHeader("X-NanoFaaS-Terminal-Execution-Id", "remote-id")
                    .addHeader("X-NanoFaaS-Offloaded", "http://peer.test")
                    .setBody("{\"executionId\":\"local-id\",\"status\":\"success\"}"));
        }
        assertThat(execute("invoke", "echo", "-d", "{}")).isZero();
        assertThat(err.size()).isZero();
        assertThat(execute("invoke", "echo", "-d", "{}", "--show-routing")).isZero();
        assertThat(err.toString()).contains("edge-17", "remote-id", "http://peer.test");
        assertThat(out.toString()).contains("local-id").doesNotContain("edge-17", "remote-id", "peer.test");
        err.reset();
        assertThat(execute("invoke", "echo", "-d", "{}", "--show-routing")).isOne();
        assertThat(err.toString()).contains("502", "http://peer.test");
    }
}
