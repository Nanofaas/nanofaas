package it.unimib.datai.nanofaas.sdk.lite.handler;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import it.unimib.datai.nanofaas.sdk.lite.callback.CallbackClient;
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

/** #354 B03 and B04: Lite request completion and terminal callbacks. */
class InvokeHandlerRuntimeParityTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final BlockingQueue<byte[]> callbacks = new LinkedBlockingQueue<>();

    private HttpServer receiver() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            callbacks.add(exchange.getRequestBody().readAllBytes());
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();
        return server;
    }

    private HttpResponse<String> invoke(HttpServer server, String id, String body) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"
                        + server.getAddress().getPort() + "/invoke"))
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "application/json").header("X-Execution-Id", id)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private void run(it.unimib.datai.nanofaas.common.runtime.FunctionHandler function, RuntimeLimits limits,
                     ThrowingConsumer<HttpServer> body) throws Exception {
        HttpServer callbackServer = receiver();
        var callbackClient = new CallbackClient(mapper,
                "http://127.0.0.1:" + callbackServer.getAddress().getPort() + "/complete");
        var executor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(4));
        var handler = new InvokeHandler(function, callbackClient, new RuntimeMetrics("parity"), mapper,
                "parity", executor, 1_000, limits);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/invoke", handler);
        server.start();
        try {
            body.accept(server);
        } finally {
            server.stop(0);
            handler.shutdown(Duration.ofSeconds(1));
            callbackClient.close(Duration.ofSeconds(1));
            executor.shutdownNow();
            callbackServer.stop(0);
        }
    }

    interface ThrowingConsumer<T> { void accept(T value) throws Exception; }

    /** B03: a JSON null body is answered, and the runtime keeps serving. */
    @Test
    void aJsonNullBodyIsRejectedWithAFiniteResponse() throws Exception {
        run(request -> Map.of("ok", true), new RuntimeLimits(2, 4, 4096, 1024, 1024, 1024), server -> {
            assertEquals(400, invoke(server, "null-lite-01", "null").statusCode());
            assertEquals(200, invoke(server, "valid-lite-01", "{\"input\":{}}").statusCode());
        });
    }

    /** B04: output within the output limit but over the callback limit still yields an error callback. */
    @Test
    void anOversizedTerminalCallbackIsReplacedByABoundedError() throws Exception {
        run(request -> Map.of("words", "word-extra ".repeat(30)), new RuntimeLimits(2, 4, 4096, 1024, 1024, 256), server -> {
            assertEquals(500, invoke(server, "large-lite-01", "{\"input\":{}}").statusCode());
            byte[] callback = callbacks.poll(5, TimeUnit.SECONDS);
            assertNotNull(callback, "the contract requires an error callback within the limit");
            assertTrue(callback.length <= 256);
            assertTrue(new String(callback).contains("\"success\":false"));
        });
    }
}
