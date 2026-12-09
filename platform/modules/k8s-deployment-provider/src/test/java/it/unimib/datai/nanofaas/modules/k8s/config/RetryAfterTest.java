package it.unimib.datai.nanofaas.modules.k8s.config;

import com.sun.net.httpserver.HttpServer;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/** #299: a management request refused with 429 and Retry-After is not retried before that delay. */
class RetryAfterTest {

    @Test
    void aThrottledRequestWaitsForRetryAfterBeforeItsRetry() throws Exception {
        List<Long> arrivals = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            arrivals.add(System.nanoTime());
            if (arrivals.size() == 1) {
                exchange.getResponseHeaders().add("Retry-After", "1");
                exchange.sendResponseHeaders(429, -1);
            } else {
                byte[] body = """
                        {"apiVersion":"apps/v1","kind":"Deployment","metadata":{"name":"fn","namespace":"probe"}}"""
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(201, body.length);
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        server.start();
        var config = new ConfigBuilder()
                .withMasterUrl("http://127.0.0.1:" + server.getAddress().getPort())
                .withRequestRetryBackoffInterval(100)
                .withRequestRetryBackoffLimit(3)
                .build();
        try (KubernetesClient client = KubernetesClientConfig.kubernetesClient(config)) {
            client.apps().deployments().inNamespace("probe").resource(new DeploymentBuilder()
                    .withNewMetadata().withName("fn").endMetadata().build()).create();
        } finally {
            server.stop(0);
        }

        assertThat(arrivals).hasSize(2);
        assertThat((arrivals.get(1) - arrivals.get(0)) / 1_000_000).isGreaterThanOrEqualTo(1_000);
    }

    @Test
    void retryAfterIsReadAsDelaySecondsOrAnHttpDate() {
        assertThat(RetryAfterInterceptor.retryAfterMillis("5")).isEqualTo(5_000);
        String inThreeSeconds = java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME
                .format(java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC).plusSeconds(3));
        assertThat(RetryAfterInterceptor.retryAfterMillis(inThreeSeconds)).isBetween(1_000L, 3_000L);
        assertThat(RetryAfterInterceptor.retryAfterMillis(null)).isZero();
        assertThat(RetryAfterInterceptor.retryAfterMillis("soon")).isZero();
    }
}
