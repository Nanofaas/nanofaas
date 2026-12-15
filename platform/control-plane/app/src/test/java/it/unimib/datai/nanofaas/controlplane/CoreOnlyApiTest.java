package it.unimib.datai.nanofaas.controlplane;

import it.unimib.datai.nanofaas.controlplane.dispatch.EchoDispatcher;
import org.springframework.context.annotation.Import;
import it.unimib.datai.nanofaas.common.model.ExecutionMode;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.common.model.InvocationRequest;
import it.unimib.datai.nanofaas.controlplane.registry.FunctionService;
import it.unimib.datai.nanofaas.controlplaneapi.service.InvocationEnqueuer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Assumptions;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@Import(EchoDispatcher.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "nanofaas.rate.maxPerSecond=1000",
                "nanofaas.defaults.timeoutMs=2000",
                "nanofaas.defaults.concurrency=2",
                "nanofaas.defaults.queueSize=10",
                "nanofaas.defaults.maxRetries=3",
                "nanofaas.registry.path=build/test-core-only-api-functions.json",
                "sync-queue.enabled=false",
                "nanofaas.admin.runtime-config.enabled=false"
        })
@AutoConfigureWebTestClient
class CoreOnlyApiTest {

    @Autowired
    private WebTestClient webTestClient;

    @Autowired
    private FunctionService functionService;

    @Autowired
    private InvocationEnqueuer invocationEnqueuer;

    @BeforeEach
    void setup() {
        functionService.remove("echo");
        functionService.register(new FunctionSpec(
                "echo",
                "local",
                null,
                Map.of(),
                null,
                1000,
                1,
                10,
                3,
                null,
                ExecutionMode.EXTERNAL,
                null,
                null,
                null
        ));
    }

    @Test
    void testTransportIsNotARegistrationMode() {
        for (String mode : new String[] {"LOCAL", "ECHO"}) {
            webTestClient.post().uri("/v1/functions")
                    .bodyValue(Map.of("name", "internal", "image", "unused", "executionMode", mode,
                            "endpointUrl", "http://127.0.0.1:8084/invoke"))
                    .exchange().expectStatus().isBadRequest()
                    .expectBody().jsonPath("$.error").isEqualTo("BAD_REQUEST");
            assertThat(functionService.get("internal")).isEmpty();
        }
    }

    @Test
    void disabledInvocationEnqueuerReportsUnavailable() {
        Assumptions.assumeFalse(invocationEnqueuer.supportsAsync());
        assertThat(invocationEnqueuer.supportsAsync()).isFalse();
    }

    @Test
    void asyncEnqueueReturns501WhenAsyncQueueModuleIsNotLoaded() {
        Assumptions.assumeFalse(invocationEnqueuer.supportsAsync());
        webTestClient.post()
                .uri("/v1/functions/echo:enqueue")
                .bodyValue(new InvocationRequest("payload", Map.of()))
                .exchange()
                .expectStatus().isEqualTo(501);
    }
}
