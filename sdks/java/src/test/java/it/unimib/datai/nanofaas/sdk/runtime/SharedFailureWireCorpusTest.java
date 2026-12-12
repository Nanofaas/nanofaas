package it.unimib.datai.nanofaas.sdk.runtime;

import it.unimib.datai.nanofaas.common.runtime.FunctionHandler;
import it.unimib.datai.nanofaas.common.runtime.HandlerResponse;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs the shared failure corpus against a real Spring Boot runtime on a real port. Every case
 * is answered over HTTP only: a callback destination from {@code CALLBACK_URL},
 * {@code X-Callback-Url}, both or neither must receive nothing, and a valid request after each
 * case must succeed.
 */
class SharedFailureWireCorpusTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final AtomicReference<String> CASE = new AtomicReference<>("success");
    private static final AtomicInteger STARTS = new AtomicInteger();
    private static final AtomicInteger MAX_OUTPUT = new AtomicInteger();

    public static final class Unserializable {
        public String getValue() { throw new IllegalStateException("encoding fault"); }
    }

    /** Not a component: the runtime package is component-scanned, so the handler is registered explicitly. */
    @EnableAutoConfiguration
    static class ContractApp {
        static FunctionHandler contract() {
            return request -> {
                STARTS.incrementAndGet();
                return switch (CASE.get()) {
                    case "handler-error" -> throw new IllegalStateException("contract failure");
                    case "handler-timeout" -> {
                        try {
                            Thread.sleep(Duration.ofSeconds(10));
                        } catch (InterruptedException cancelled) {
                            Thread.currentThread().interrupt();
                        }
                        yield Map.of("result", "late");
                    }
                    case "output-too-large" -> "x".repeat(MAX_OUTPUT.get());
                    case "envelope-serialization-failure" ->
                            new HandlerResponse(new Unserializable(), 201, Map.of(), null);
                    default -> Map.of("result", "ok");
                };
            };
        }
    }

    @Test
    void incompleteUploadsDoNotPoisonLaterRequests() throws Exception {
        JsonNode corpus = MAPPER.readTree(Files.readAllBytes(
                CorpusTestSupport.find("sdks/runtime-contract/failure-wire-corpus.json")));
        JsonNode config = corpus.path("config");
        String payload = corpus.path("invocationEnvelope").path("valid").toString();
        CASE.set("success");
        STARTS.set(0);
        try (var app = new SpringApplicationBuilder(ContractApp.class)
                .web(WebApplicationType.SERVLET)
                .properties("server.port=0", "management.server.port=-1",
                        "nanofaas.input.max-bytes=16384", "nanofaas.body.read.timeout-ms=150")
                .initializers((GenericApplicationContext context) ->
                        context.registerBean("contract", FunctionHandler.class, ContractApp::contract))
                .run()) {
            int port = ((WebServerApplicationContext) app).getWebServer().getPort();
            for (int i = 0; i < 3; i++) {
                long start = System.nanoTime();
                String[] timeout = partialUpload(port, "stall-" + i, null, config.path("deadlineMs").asInt());
                assertEquals("408", timeout[0]);
                assertTrue(Duration.ofNanos(System.nanoTime() - start).toMillis() < 750,
                        "the 150 ms deadline must not wait for Tomcat's one-second timeout scan");
                assertEquals(200, invoke(port, payload, "next-" + i, null, config).statusCode());
            }
            assertEquals(200, chunked(port, payload).statusCode());
            String split = payload.substring(0, 1) + " ".repeat(10000) + payload.substring(1);
            assertEquals(200, invoke(port, split, "split", null, config).statusCode());
            assertEquals(413, chunked(port, "x".repeat(16385)).statusCode());
            assertEquals(5, STARTS.get());
        }
    }

    private static HttpResponse<String> chunked(int port, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/invoke"))
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "application/json")
                .header("X-Execution-Id", "chunked")
                .POST(HttpRequest.BodyPublishers.ofInputStream(() ->
                        new java.io.ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8))))
                .build();
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "env", "header", "both"})
    void answersEveryCaseOverHttpWithoutCallbacks(String source) throws Exception {
        JsonNode corpus = MAPPER.readTree(Files.readAllBytes(
                CorpusTestSupport.find("sdks/runtime-contract/failure-wire-corpus.json")));
        CorpusTestSupport.validate(corpus);
        JsonNode config = corpus.path("config");
        MAX_OUTPUT.set(config.path("maxOutputBytes").asInt());
        List<String> received = new CopyOnWriteArrayList<>();
        try (MockWebServer receiver = new MockWebServer()) {
            receiver.setDispatcher(new Dispatcher() {
                @Override public MockResponse dispatch(RecordedRequest request) {
                    received.add(request.getMethod() + " " + request.getPath());
                    return new MockResponse().setResponseCode(204);
                }
            });
            receiver.start();
            String destination = receiver.url(config.path("legacyCallbackPath").asText()).toString();
            Map<String, Object> properties = new HashMap<>(Map.of(
                    "server.port", 0,
                    "management.server.port", -1,
                    "nanofaas.handler.timeout-ms", config.path("handlerTimeoutMs").asLong(),
                    "nanofaas.output.max-bytes", config.path("maxOutputBytes").asInt(),
                    "nanofaas.body.read.timeout-ms", config.path("bodyReadTimeoutMs").asLong()));
            if (source.equals("env") || source.equals("both")) properties.put("CALLBACK_URL", destination);
            String header = source.equals("header") || source.equals("both") ? destination : null;
            ConfigurableApplicationContext app = new SpringApplicationBuilder(ContractApp.class)
                    .web(WebApplicationType.SERVLET).properties(properties)
                    .initializers((GenericApplicationContext context) ->
                            context.registerBean("contract", FunctionHandler.class, ContractApp::contract))
                    .run();
            List<String> failures = new ArrayList<>();
            try {
                int port = ((WebServerApplicationContext) app).getWebServer().getPort();
                HandlerExecutor handlers = app.getBean(HandlerExecutor.class);
                var cases = corpus.path("contractDefinitions").properties();
                for (var entry : cases) {
                    String name = entry.getKey();
                    for (String malformed : malformedBodies(corpus, name)) {
                        for (boolean withId : idPresence(corpus, name)) {
                            String label = name + (malformed == null ? "" : " " + malformed)
                                    + (withId ? "" : " without execution ID");
                            try {
                                runCase(corpus, entry.getValue(), name, withId, malformed, header, port, handlers);
                            } catch (AssertionError | Exception failure) {
                                failures.add(label + ": " + failure.getMessage());
                            }
                        }
                    }
                }
            } finally {
                app.close();
            }
            if (!received.isEmpty()) failures.add("callback receiver got " + received);
            assertTrue(failures.isEmpty(), "source=" + source + " violations:\n  " + String.join("\n  ", failures));
        }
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
                                String callbackHeader, int port, HandlerExecutor handlers) throws Exception {
        JsonNode config = corpus.path("config");
        String executionId = config.path("executionId").asText() + "-" + name;
        STARTS.set(0);
        CASE.set(name);
        int status;
        JsonNode body;
        if (name.equals("ingress-io-timeout")) {
            String[] response = partialUpload(port, executionId, callbackHeader,
                    config.path("deadlineMs").asInt());
            status = Integer.parseInt(response[0]);
            body = MAPPER.readTree(response[1]);
        } else {
            String payload = malformed != null ? malformed
                    : corpus.path("invocationEnvelope").path("valid").toString();
            HttpResponse<String> response = invoke(port, payload, withId ? executionId : null,
                    callbackHeader, config);
            status = response.statusCode();
            body = MAPPER.readTree(response.body().isEmpty() ? "null" : response.body());
        }
        await().atMost(Duration.ofMillis(config.path("deadlineMs").asLong()))
                .until(() -> handlers.activeHandlerCount() == 0);
        assertEquals(expected.path("httpStatus").asInt(), status, "HTTP status");
        assertEquals(expected.path("handlerStarted").asBoolean() ? 1 : 0, STARTS.get(), "handler starts");
        if (expected.path("errorCode").isNull()) {
            assertEquals(corpus.path("successOutput"), body, "success body");
        } else {
            assertEquals(expected.path("errorCode").asText(), body.path("error").path("code").asText(), "error code in " + body);
            assertTrue(body.path("error").path("message").isString(), "error message in " + body);
            assertFalse(body.path("error").path("message").asText().isBlank(), "error message in " + body);
        }
        CASE.set("success");
        HttpResponse<String> followUp = invoke(port, corpus.path("invocationEnvelope").path("valid").toString(),
                executionId + "-follow-up", callbackHeader, config);
        assertEquals(200, followUp.statusCode(), "follow-up after " + name + ": " + followUp.body());
    }

    private static HttpResponse<String> invoke(int port, String payload, String executionId,
                                               String callbackHeader, JsonNode config) throws Exception {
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

    /** Sends the headers and one body byte of a longer body, then waits for the runtime's answer. */
    private static String[] partialUpload(int port, String executionId, String callbackHeader, int deadlineMs)
            throws Exception {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(deadlineMs);
            OutputStream out = socket.getOutputStream();
            String head = "POST /invoke HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/json\r\n"
                    + "Content-Length: 64\r\nX-Execution-Id: " + executionId + "\r\n"
                    + (callbackHeader == null ? "" : "X-Callback-Url: " + callbackHeader + "\r\n") + "\r\n{";
            out.write(head.getBytes(StandardCharsets.US_ASCII));
            out.flush();
            InputStream in = socket.getInputStream();
            String raw = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            String statusLine = raw.substring(0, raw.indexOf("\r\n"));
            String payload = raw.substring(raw.indexOf("\r\n\r\n") + 4);
            if (raw.toLowerCase(java.util.Locale.ROOT).contains("transfer-encoding: chunked")) {
                payload = dechunk(payload);
            }
            return new String[] {statusLine.split(" ")[1], payload};
        }
    }

    private static String dechunk(String chunked) {
        StringBuilder out = new StringBuilder();
        int index = 0;
        while (index < chunked.length()) {
            int lineEnd = chunked.indexOf("\r\n", index);
            int size = Integer.parseInt(chunked.substring(index, lineEnd).trim(), 16);
            if (size == 0) break;
            out.append(chunked, lineEnd + 2, lineEnd + 2 + size);
            index = lineEnd + 2 + size + 2;
        }
        return out.toString();
    }
}
