package it.unimib.datai.nanofaas.sdk.lite.handler;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import it.unimib.datai.nanofaas.sdk.lite.metrics.RuntimeMetrics;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/** #354 B03: Lite request completion. */
class InvokeHandlerRuntimeParityTest {
    private final ObjectMapper mapper = new ObjectMapper();

    private HttpResponse<String> invoke(HttpServer server, String id, String body) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"
                        + server.getAddress().getPort() + "/invoke"))
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "application/json").header("X-Execution-Id", id)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private void run(it.unimib.datai.nanofaas.common.runtime.FunctionHandler function, RuntimeLimits limits,
                     ThrowingConsumer<HttpServer> body) throws Exception {
        var handler = new InvokeHandler(function, new RuntimeMetrics("parity"), mapper,
                "parity", 1_000, limits);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/invoke", handler);
        server.start();
        try {
            body.accept(server);
        } finally {
            server.stop(0);
            handler.shutdown(Duration.ofSeconds(1));
        }
    }

    interface ThrowingConsumer<T> { void accept(T value) throws Exception; }

    /** B03: a JSON null body is answered, and the runtime keeps serving. */
    @Test
    void aJsonNullBodyIsRejectedWithAFiniteResponse() throws Exception {
        run(request -> Map.of("ok", true), new RuntimeLimits(2, 1024, 1024), server -> {
            assertEquals(400, invoke(server, "null-lite-01", "null").statusCode());
            assertEquals(200, invoke(server, "valid-lite-01", "{\"input\":{}}").statusCode());
        });
    }

}
