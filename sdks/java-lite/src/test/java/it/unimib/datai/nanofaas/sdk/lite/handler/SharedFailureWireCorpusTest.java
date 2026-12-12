package it.unimib.datai.nanofaas.sdk.lite.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Runs the shared failure corpus against the real Lite runtime in a child JVM, so that
 * {@code CALLBACK_URL} is a real environment variable. Every case is answered over HTTP only:
 * a destination from the environment, {@code X-Callback-Url}, both or neither receives nothing.
 */
class SharedFailureWireCorpusTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    static Path find(String relative) {
        for (Path root = Path.of("").toAbsolutePath(); root != null; root = root.getParent())
            if (Files.isRegularFile(root.resolve(relative))) return root.resolve(relative);
        throw new AssertionError("missing " + relative);
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "env", "header", "both"})
    void answersEveryCaseOverHttpWithoutCallbacks(String source) throws Exception {
        JsonNode corpus = MAPPER.readTree(Files.readAllBytes(find("sdks/runtime-contract/failure-wire-corpus.json")));
        Process validator = new ProcessBuilder("python3", find("sdks/runtime-contract/validate_saturation_wire_corpus.py").toString(),
                find("sdks/runtime-contract/failure-wire-corpus.json").toString()).redirectErrorStream(true).start();
        assertTrue(validator.waitFor(10, TimeUnit.SECONDS));
        assertEquals(0, validator.exitValue(), new String(validator.getInputStream().readAllBytes()));
        JsonNode config = corpus.path("config");
        List<String> received = new CopyOnWriteArrayList<>();
        HttpServer receiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        receiver.createContext("/", exchange -> {
            received.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath());
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        receiver.start();
        String destination = "http://127.0.0.1:" + receiver.getAddress().getPort() + config.path("legacyCallbackPath").asText();
        ProcessBuilder child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"),
                "-Dnanofaas.handler.timeout.ms=" + config.path("handlerTimeoutMs").asLong(),
                "-Dnanofaas.output.max.bytes=" + config.path("maxOutputBytes").asInt(),
                "-Dnanofaas.body.read.timeout.ms=" + config.path("bodyReadTimeoutMs").asLong(),
                FailureCorpusRuntimeMain.class.getName()).redirectErrorStream(true);
        child.environment().remove("CALLBACK_URL");
        if (source.equals("env") || source.equals("both")) child.environment().put("CALLBACK_URL", destination);
        String header = source.equals("header") || source.equals("both") ? destination : null;
        Process runtime = child.start();
        BlockingQueue<String> starts = new LinkedBlockingQueue<>();
        CompletableFuture<Integer> port = new CompletableFuture<>();
        Thread.ofVirtual().start(() -> {
            try (var lines = new BufferedReader(new InputStreamReader(runtime.getInputStream(), StandardCharsets.UTF_8))) {
                for (String line; (line = lines.readLine()) != null; ) {
                    if (line.startsWith("PORT ")) port.complete(Integer.parseInt(line.substring(5).strip()));
                    if (line.startsWith("START ")) starts.add(line.substring(6).strip());
                }
            } catch (Exception ex) { port.completeExceptionally(ex); }
            port.completeExceptionally(new AssertionError("runtime exited before listening"));
        });
        List<String> failures = new ArrayList<>();
        try {
            int ingress = port.get(10, TimeUnit.SECONDS);
            for (var entry : corpus.path("contractDefinitions").properties()) {
                String name = entry.getKey();
                for (String malformed : malformedBodies(corpus, name)) {
                    for (boolean withId : idPresence(corpus, name)) {
                        try {
                            runCase(corpus, entry.getValue(), name, withId, malformed, header, ingress, starts);
                        } catch (AssertionError | Exception failure) {
                            failures.add(name + (malformed == null ? "" : " " + malformed)
                                    + (withId ? "" : " without execution ID") + ": " + failure.getMessage());
                        }
                    }
                }
            }
        } finally {
            runtime.destroy();
            assertTrue(runtime.waitFor(10, TimeUnit.SECONDS), "runtime did not stop");
            receiver.stop(0);
        }
        if (!received.isEmpty()) failures.add("callback receiver got " + received);
        assertTrue(failures.isEmpty(), "source=" + source + " violations:\n  " + String.join("\n  ", failures));
    }

    static List<String> malformedBodies(JsonNode corpus, String name) {
        if (!name.equals("malformed-invocation-json")) return java.util.Collections.singletonList(null);
        List<String> bodies = new ArrayList<>();
        corpus.path("invocationEnvelope").path("malformedBodies").forEach(body -> bodies.add(body.asText()));
        return bodies;
    }

    static List<Boolean> idPresence(JsonNode corpus, String name) {
        if (!name.equals("malformed-invocation-json")) return List.of(true);
        List<Boolean> ids = new ArrayList<>();
        corpus.path("invocationEnvelope").path("malformedExecutionIds").forEach(id -> ids.add(id.asText().equals("present")));
        return ids;
    }

    private static void runCase(JsonNode corpus, JsonNode expected, String name, boolean withId, String malformed,
                                String callbackHeader, int port, BlockingQueue<String> starts) throws Exception {
        JsonNode config = corpus.path("config");
        String executionId = config.path("executionId").asText() + "-" + name;
        int status;
        JsonNode body;
        if (name.equals("ingress-io-timeout")) {
            String[] response = partialUpload(port, executionId, callbackHeader, config.path("deadlineMs").asInt());
            status = Integer.parseInt(response[0]);
            body = MAPPER.readTree(response[1]);
        } else {
            String payload = malformed != null ? malformed
                    : corpus.path("invocationEnvelope").path("valid").toString();
            HttpResponse<String> response = invoke(port, payload, withId ? executionId : null, callbackHeader, config);
            status = response.statusCode();
            body = MAPPER.readTree(response.body().isEmpty() ? "null" : response.body());
        }
        assertEquals(expected.path("httpStatus").asInt(), status, "HTTP status of " + body);
        if (expected.path("errorCode").isNull()) {
            assertEquals(corpus.path("successOutput"), body, "success body");
        } else {
            JsonNode known = corpus.path("knownDifferences").path("java-lite").path(name).path("errorCode");
            String code = (known.isMissingNode() ? expected.path("errorCode") : known).asText();
            assertEquals(code, body.path("error").path("code").asText(), "error code in " + body);
            assertFalse(body.path("error").path("message").asText().isBlank(), "error message in " + body);
        }
        HttpResponse<String> followUp = invoke(port, corpus.path("invocationEnvelope").path("valid").toString(),
                executionId + "-follow-up", callbackHeader, config);
        assertEquals(200, followUp.statusCode(), "follow-up after " + name + ": " + followUp.body());

        // The child's stdout can lag behind HTTP. Its follow-up START delimits this case,
        // including cases that must not have started a handler at all.
        long deadlineMs = config.path("deadlineMs").asLong();
        if (expected.path("handlerStarted").asBoolean()) {
            assertEquals(executionId, starts.poll(deadlineMs, TimeUnit.MILLISECONDS), "handler start");
        }
        assertEquals(executionId + "-follow-up", starts.poll(deadlineMs, TimeUnit.MILLISECONDS),
                "next handler start");
    }

    private static HttpResponse<String> invoke(int port, String payload, String executionId, String callbackHeader,
                                               JsonNode config) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/invoke"))
                .timeout(Duration.ofMillis(config.path("deadlineMs").asLong()))
                .header("Content-Type", "application/json")
                .header("X-Trace-Id", config.path("traceId").asText())
                .header("X-Dispatch-Attempt", config.path("dispatchAttempt").asText())
                .POST(HttpRequest.BodyPublishers.ofString(payload));
        if (executionId != null) request.header("X-Execution-Id", executionId);
        if (callbackHeader != null) request.header("X-Callback-Url", callbackHeader);
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    /** Sends the headers and one byte of a longer body; the runtime must answer on its read deadline. */
    private static String[] partialUpload(int port, String executionId, String callbackHeader, int deadlineMs)
            throws Exception {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(deadlineMs);
            OutputStream out = socket.getOutputStream();
            out.write(("POST /invoke HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/json\r\n"
                    + "Content-Length: 64\r\nX-Execution-Id: " + executionId + "\r\n"
                    + (callbackHeader == null ? "" : "X-Callback-Url: " + callbackHeader + "\r\n") + "\r\n{")
                    .getBytes(StandardCharsets.US_ASCII));
            out.flush();
            InputStream in = socket.getInputStream();
            String raw = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            String statusLine = raw.substring(0, raw.indexOf("\r\n"));
            return new String[] {statusLine.split(" ")[1], raw.substring(raw.indexOf("\r\n\r\n") + 4)};
        }
    }
}
