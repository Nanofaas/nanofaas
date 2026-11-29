package it.unimib.datai.nanofaas.controlplane.dispatch;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import it.unimib.datai.nanofaas.common.model.ExecutionMode;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.common.model.InvocationRequest;
import it.unimib.datai.nanofaas.controlplane.config.DispatchConnectionPool;
import it.unimib.datai.nanofaas.controlplane.config.HttpClientConfig;
import it.unimib.datai.nanofaas.controlplane.config.HttpClientProperties;
import it.unimib.datai.nanofaas.controlplane.scheduler.InvocationKind;
import it.unimib.datai.nanofaas.controlplane.scheduler.InvocationTask;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * A dispatch the control plane's own connection pool cannot take is the control plane's
 * saturation: a 503 the caller may retry, not a 502 that blames the function.
 */
class DispatchPoolSaturationTest {

    @Test
    void aFullPendingQueueIsA503NotAnUpstreamError() throws Exception {
        HttpClientProperties http = new HttpClientProperties(
                null, null, 1, 1, null, null, null, null, null, null);
        try (MockWebServer server = new MockWebServer();
             DispatchConnectionPool pool = new DispatchConnectionPool(http, new SimpleMeterRegistry())) {
            for (int i = 0; i < 2; i++) {
                server.enqueue(new MockResponse().setBody("{}").addHeader("Content-Type", "application/json")
                        .setHeadersDelay(500, TimeUnit.MILLISECONDS));
            }
            server.start();
            ExternalDispatcher dispatcher =
                    new ExternalDispatcher(new HttpClientConfig().webClient(WebClient.builder(), http, pool.provider()));
            String endpoint = server.url("/invoke").toString();

            var holding = dispatcher.dispatch(task(endpoint));
            assertThat(server.takeRequest(2, TimeUnit.SECONDS)).as("the one connection is in use").isNotNull();
            var waiting = dispatcher.dispatch(task(endpoint));
            await().atMost(Duration.ofSeconds(2)).until(() -> pool.pendingAcquireCount() == 1);

            DispatchResult refused = dispatcher.dispatch(task(endpoint)).get(2, TimeUnit.SECONDS);

            assertThat(refused.result().statusCode()).isEqualTo(503);
            assertThat(refused.result().error().code()).isEqualTo("RUNTIME_HANDLER_SATURATED");
            assertThat(holding.get(5, TimeUnit.SECONDS).result().success()).isTrue();
            assertThat(waiting.get(5, TimeUnit.SECONDS).result().success()).isTrue();
        }
    }

    private static InvocationTask task(String endpoint) {
        FunctionSpec spec = new FunctionSpec("fn", "image", null, Map.of(), null, 5_000, 4, 10, 0,
                endpoint, ExecutionMode.EXTERNAL, null, null, null);
        return new InvocationTask("execution", "fn", spec, new InvocationRequest("input", null), null, null,
                Instant.now(), 1, InvocationKind.SYNC);
    }
}
