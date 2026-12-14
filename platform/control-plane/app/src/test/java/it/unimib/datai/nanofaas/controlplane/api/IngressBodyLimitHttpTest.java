package it.unimib.datai.nanofaas.controlplane.api;

import it.unimib.datai.nanofaas.controlplane.registry.FunctionService;
import it.unimib.datai.nanofaas.controlplane.service.RateLimiter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.BodyInserters;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "nanofaas.invocation-capacity.ingress-body-bytes=64",
                "nanofaas.rate.maxPerSecond=1000000",
                "nanofaas.registry.path=build/test-ingress-body-limit-functions.json",
                "sync-queue.enabled=false"
        })
@AutoConfigureWebTestClient(timeout = "3s")
class IngressBodyLimitHttpTest {

    private static final int BODY_LIMIT = 64;

    @Autowired
    private WebTestClient webClient;

    @Autowired
    private FunctionService functionService;

    @Autowired
    private RateLimiter rateLimiter;

    @Test
    void splitOversizeBodyGets413AndCleanEof(@LocalServerPort int port) throws IOException {
        try (Socket client = new Socket("127.0.0.1", port)) {
            client.setSoTimeout(250);
            var input = client.getInputStream();
            var output = client.getOutputStream();
            output.write(("POST /v1/functions/missing:invoke HTTP/1.1\r\nHost: localhost\r\n"
                    + "Connection: close\r\nContent-Type: application/json\r\nContent-Length: 100\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            // Hold the body until the server has had a chance to process the headers.
            assertThrows(SocketTimeoutException.class, input::read);
            client.setSoTimeout(3000);
            output.write(new byte[100]);
            assertThat(new String(input.readAllBytes(), StandardCharsets.US_ASCII))
                    .startsWith("HTTP/1.1 413 ").endsWith("\r\n\r\n");
        }
    }

    @Test
    void declaredContentLengthAboveTheLimitReturns413BeforeControllerParsing() {
        String body = invocationJsonWithLength(BODY_LIMIT + 1);

        webClient.post()
                .uri("/v1/functions/missing:invoke")
                .contentType(MediaType.APPLICATION_JSON)
                .contentLength(body.getBytes(StandardCharsets.UTF_8).length)
                .bodyValue(body)
                .exchange()
                .expectStatus().isEqualTo(413);

        assertThat(functionService.get("missing")).isEmpty();
    }

    @Test
    void boundedIngressPrecedesRateAndReplayShortcuts() {
        rateLimiter.setMaxPerSecond(0);
        try {
            webClient.post()
                    .uri("/v1/functions/missing:invoke")
                    .header("Idempotency-Key", "existing-or-new-is-irrelevant")
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(invocationJsonWithLength(BODY_LIMIT + 1))
                    .exchange()
                    .expectStatus().isEqualTo(413);
        } finally {
            rateLimiter.setMaxPerSecond(1_000_000);
        }
    }

    @Test
    void chunkedBodyCrossingTheLimitReturns413AndTheConnectionRemainsUsable() {
        Flux<DataBuffer> body = Flux.concat(
                        Mono.just(buffer("{\"input\":\"" + "x".repeat(50))),
                        Mono.just(buffer("xxxxx")),
                        Mono.<DataBuffer>never());

        webClient.post()
                .uri("/v1/functions/missing:invoke")
                .contentType(MediaType.APPLICATION_JSON)
                .body(BodyInserters.fromDataBuffers(body))
                .exchange()
                .expectStatus().isEqualTo(413);

        webClient.post()
                .uri("/v1/functions/missing:invoke")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(invocationJsonWithLength(BODY_LIMIT))
                .exchange()
                .expectStatus().isNotFound();
    }

    @Test
    void bodyExactlyAtTheLimitReachesNormalRouting() {
        String body = invocationJsonWithLength(BODY_LIMIT);

        webClient.post()
                .uri("/v1/functions/missing:invoke")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body)
                .exchange()
                .expectStatus().isNotFound();
    }

    @Test
    void repeatedOversizedBodiesLeaveNoIngressStateThatRejectsTheNextBoundedBody() {
        String oversized = invocationJsonWithLength(BODY_LIMIT + 1);
        for (int request = 0; request < 32; request++) {
            webClient.post()
                    .uri("/v1/functions/missing:enqueue")
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(oversized)
                    .exchange()
                    .expectStatus().isEqualTo(413);
        }

        webClient.post()
                .uri("/v1/functions/missing:enqueue")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(invocationJsonWithLength(BODY_LIMIT))
                .exchange()
                .expectStatus().isNotFound();
    }

    private static DataBuffer buffer(String value) {
        return DefaultDataBufferFactory.sharedInstance.wrap(value.getBytes(StandardCharsets.UTF_8));
    }

    private static String invocationJsonWithLength(int byteLength) {
        String envelope = "{\"input\":\"\",\"metadata\":{}}";
        String body = envelope.replace("\"\",", "\"" + "x".repeat(byteLength - envelope.length()) + "\",");
        assertThat(body.getBytes(StandardCharsets.UTF_8)).hasSize(byteLength);
        return body;
    }
}
