package it.unimib.datai.nanofaas.sdk.lite;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** #354 B07: the configured shutdown timeout bounds stop() when the builder does not set one. */
class RuntimeShutdownSettingTest {
    @Test
    void stopHonoursTheConfiguredShutdownTimeout() throws Exception {
        var entered = new CountDownLatch(1);
        NanofaasRuntime runtime;
        System.setProperty("nanofaas.shutdown.timeout.ms", "200");
        try {
            runtime = NanofaasRuntime.builder().port(0).functionName("shutdown").handler(request -> {
                entered.countDown();
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                while (System.nanoTime() < until) Thread.onSpinWait();   // ignores cancellation
                return Map.of("ok", true);
            }).build();
        } finally {
            System.clearProperty("nanofaas.shutdown.timeout.ms");
        }
        Thread.ofPlatform().daemon().start(runtime::start);
        var client = HttpClient.newHttpClient();
        client.sendAsync(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + runtime.getPort() + "/invoke"))
                .header("Content-Type", "application/json").header("X-Execution-Id", "busy")
                .POST(HttpRequest.BodyPublishers.ofString("{\"input\":{}}")).build(), HttpResponse.BodyHandlers.discarding());
        assertTrue(entered.await(5, TimeUnit.SECONDS));

        long started = System.nanoTime();
        runtime.stop();
        long tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertTrue(tookMs < 2_000, "stop took " + tookMs + " ms against a 200 ms setting");
    }
}
