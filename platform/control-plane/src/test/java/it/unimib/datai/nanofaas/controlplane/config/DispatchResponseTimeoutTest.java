package it.unimib.datai.nanofaas.controlplane.config;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The dispatch client is shared: the direct dispatcher and the offload hop both call through it.
 * A client-wide response timeout ({@code nanofaas.http-client.read-timeout-ms}, 30 s) cut every
 * call that did not override it per request. The offload hop did not, so an offloaded function
 * with a longer timeout was cut at 30 s and reported as an unreachable peer. Each call is bounded
 * by its function's budget instead, which only the caller knows.
 */
class DispatchResponseTimeoutTest {

    @Test
    void theDispatchClientLeavesTheResponseTimeoutToEachCall() {
        HttpClientProperties properties = new HttpClientProperties(
                null, null, null, null, null, null, null, null, null, null);
        try (DispatchConnectionPool owner = new DispatchConnectionPool(properties, new SimpleMeterRegistry())) {
            assertThat(HttpClientConfig.dispatchHttpClient(properties, owner.provider()).configuration().responseTimeout())
                    .isNull();
        }
    }
}
