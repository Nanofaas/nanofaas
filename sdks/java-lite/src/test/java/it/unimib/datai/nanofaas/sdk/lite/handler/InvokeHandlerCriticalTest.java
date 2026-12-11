package it.unimib.datai.nanofaas.sdk.lite.handler;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.sun.net.httpserver.HttpServer;
import it.unimib.datai.nanofaas.common.runtime.FunctionHandler;
import it.unimib.datai.nanofaas.sdk.lite.metrics.RuntimeMetrics;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InvokeHandlerCriticalTest {
    @Test
    void customOutputIsRejectedBeforeUnlimitedTraversalOrTreeMaterialization() throws Exception {
        AtomicInteger emitted = new AtomicInteger();
        SimpleModule module = new SimpleModule();
        module.addSerializer(StreamedValue.class, new JsonSerializer<>() {
            @Override
            public void serialize(StreamedValue value, JsonGenerator generator,
                                  SerializerProvider serializers) throws IOException {
                generator.writeStartArray();
                for (int index = 0; index < 10_000; index++) {
                    generator.writeString("0123456789");
                    emitted.incrementAndGet();
                }
                generator.writeEndArray();
            }
        });
        ObjectMapper mapper = new ObjectMapper().registerModule(module);
        try (Harness harness = Harness.withoutCallback(_ -> new StreamedValue(), mapper, 64)) {
            HttpResponse<String> response = harness.invoke("{\"input\":{}}");

            assertEquals(500, response.statusCode());
            assertEquals("RUNTIME_OUTPUT_TOO_LARGE", harness.code(response));
            assertTrue(emitted.get() < 2_048);
        }
    }

    private static void await(java.util.function.BooleanSupplier condition) {
        org.awaitility.Awaitility.await().pollDelay(Duration.ZERO)
                .pollInterval(Duration.ofMillis(5))
                .atMost(Duration.ofSeconds(2)).until(condition::getAsBoolean);
    }

    private static final class StreamedValue { }

    private static final class Harness implements AutoCloseable {
        private final ObjectMapper mapper;
        private final ExecutorService requests = Executors.newVirtualThreadPerTaskExecutor();
        private final RuntimeLimits limits;
        private final InvokeHandler handler;
        private final HttpServer invokeServer;

        private Harness(FunctionHandler function, ObjectMapper mapper, int outputLimit) throws Exception {
            this.mapper = mapper;
            this.limits = new RuntimeLimits(1, 128, outputLimit);
            handler = new InvokeHandler(function, new RuntimeMetrics("critical"), mapper,
                    "critical", 1_000, limits);
            invokeServer = HttpServer.create(new InetSocketAddress(0), 0);
            invokeServer.setExecutor(requests);
            invokeServer.createContext("/invoke", handler);
            invokeServer.start();
        }

        static Harness withoutCallback(FunctionHandler function, ObjectMapper mapper, int outputLimit)
                throws Exception {
            return new Harness(function, mapper, outputLimit);
        }

        HttpResponse<String> invoke(String body) throws Exception {
            return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(
                            "http://127.0.0.1:" + invokeServer.getAddress().getPort() + "/invoke"))
                    .header("Content-Type", "application/json")
                    .header("X-Execution-Id", "exec")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                    HttpResponse.BodyHandlers.ofString());
        }

        String code(HttpResponse<String> response) throws Exception {
            return mapper.readTree(response.body()).path("error").path("code").asText();
        }

        @Override
        public void close() {
            invokeServer.stop(0);
            handler.shutdown(java.time.Duration.ofSeconds(1));
            requests.shutdownNow();
        }
    }
}
