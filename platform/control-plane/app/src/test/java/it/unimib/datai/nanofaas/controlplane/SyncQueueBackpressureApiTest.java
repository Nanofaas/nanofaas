package it.unimib.datai.nanofaas.controlplane;

import it.unimib.datai.nanofaas.controlplane.dispatch.EchoDispatcher;
import org.springframework.context.annotation.Import;
import it.unimib.datai.nanofaas.common.model.ExecutionMode;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.common.model.InvocationRequest;
import it.unimib.datai.nanofaas.controlplane.registry.FunctionService;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Import(EchoDispatcher.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "nanofaas.rate.maxPerSecond=1000",
                "nanofaas.defaults.timeoutMs=2000",
                "nanofaas.defaults.concurrency=2",
                "nanofaas.defaults.queueSize=10",
                "nanofaas.defaults.maxRetries=3",
                "nanofaas.registry.path=build/test-sync-queue-backpressure-api-functions.json",
                // Task 8 fix round (issue #208), C1: EngineSyncQueueGateway.enabled() is now
                // gated on the resolved admission profile, not sync-queue.enabled alone — with
                // both queue modules on the classpath the default profile is FUNCTION_QUEUE (the
                // brief's own table), so this test pins the sync profile explicitly to exercise
                // sync backpressure regardless of which other modules are selected.
                "nanofaas.admission.profile=sync-queue",
                "sync-queue.enabled=true",
                "sync-queue.admission-enabled=true",
                "sync-queue.max-estimated-wait=0s",
                "sync-queue.max-queue-wait=2s",
                "sync-queue.max-depth=200",
                "sync-queue.retry-after-seconds=2",
                "sync-queue.throughput-window=30s",
                "sync-queue.per-function-min-samples=50"
        })
@AutoConfigureWebTestClient
class SyncQueueBackpressureApiTest {
    @Autowired
    private WebTestClient webTestClient;

    @Autowired
    private FunctionService functionService;

    @Test
    void syncInvokeReturns429WithRetryAfter() {
        Assumptions.assumeTrue(selectedModules().contains("sync-queue"));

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

        webTestClient.post()
                .uri("/v1/functions/echo:invoke")
                .bodyValue(new InvocationRequest("payload", Map.of()))
                .exchange()
                .expectStatus().isEqualTo(429)
                .expectHeader().valueEquals("Retry-After", "2")
                .expectHeader().valueEquals("X-Queue-Reject-Reason", "est_wait");
    }

    private static Set<String> selectedModules() {
        String modules = System.getProperty("nanofaas.selectedControlPlaneModules", "");
        return Stream.of(modules.split(","))
                .map(String::trim)
                .filter(value -> !value.isEmpty())
                .collect(Collectors.toSet());
    }
}
