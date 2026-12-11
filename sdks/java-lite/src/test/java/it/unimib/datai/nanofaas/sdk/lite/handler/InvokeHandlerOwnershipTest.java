package it.unimib.datai.nanofaas.sdk.lite.handler;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import it.unimib.datai.nanofaas.sdk.lite.metrics.RuntimeMetrics;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertEquals;

class InvokeHandlerOwnershipTest {

    @Test
    void requestAdmittedAfterStopBeginsGetsTheContractStoppingOutcome() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        InvokeHandler handler = new InvokeHandler(request -> Map.of("ok", true),
                new RuntimeMetrics("stopping-admission"),
                mapper,
                "stopping-admission");
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        ExecutorService serverExecutor = Executors.newSingleThreadExecutor();
        server.setExecutor(serverExecutor);
        server.createContext("/invoke", handler);
        server.start();

        try (HttpClient client = HttpClient.newHttpClient()) {
            handler.shutdown(handler.configuredShutdownTimeout());

            HttpResponse<String> response = client.send(
                    HttpRequest.newBuilder(URI.create(
                                    "http://127.0.0.1:" + server.getAddress().getPort() + "/invoke"))
                            .header("Content-Type", "application/json")
                            .header("X-Execution-Id", "after-stop")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"input\":{}}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());

            assertEquals(503, response.statusCode());
            assertEquals("1", response.headers().firstValue("Retry-After").orElseThrow());
            assertEquals(
                    mapper.readTree("{\"error\":{\"code\":\"RUNTIME_STOPPING\",\"message\":\"Runtime is stopping\"}}"),
                    mapper.readTree(response.body()));
        } finally {
            server.stop(0);
            handler.shutdown(handler.configuredShutdownTimeout());
            serverExecutor.shutdownNow();
        }
    }

}
