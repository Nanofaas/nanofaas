package it.unimib.datai.nanofaas.controlplane.dispatch;

import it.unimib.datai.nanofaas.executionruntimeapi.InvocationKind;
import it.unimib.datai.nanofaas.executionruntimeapi.InvocationTask;
import it.unimib.datai.nanofaas.common.model.*;
import it.unimib.datai.nanofaas.deploymentproviderapi.ManagedInvocationTarget;
import okhttp3.mockwebserver.*;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.*;

class DirectManagedDispatchTest {
    @Test void resolvedEndpointReusesEnvelopeAndHeadersWithoutChangingTheSpec() throws Exception {
        try (var server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(201).setBody("{\"value\":7}")
                    .addHeader("X-NanoFaaS-Function-Status", "true").addHeader("X-Cold-Start", "true"));
            server.start();
            var target = new Target(server.url("/invoke").toString());
            var task = task(1000);
            var result = new ExternalDispatcher(WebClient.create()).dispatch(task, target).get(2, TimeUnit.SECONDS);
            var received = server.takeRequest(1, TimeUnit.SECONDS);
            assertThat(received.getHeader("X-Execution-Id")).isEqualTo("execution");
            assertThat(received.getHeader("X-Dispatch-Attempt")).isEqualTo("2");
            assertThat(received.getHeader("X-Trace-Id")).isEqualTo("trace");
            assertThat(received.getHeader("Idempotency-Key")).isEqualTo("key");
            assertThat(result.result().success()).isTrue(); assertThat(result.coldStart()).isTrue();
            assertThat(task.functionSpec().endpointUrl()).isEqualTo("http://unused.invalid/invoke");
            awaitClosed(target); assertThat(target.sent.get()).isEqualTo(1);
        }
    }
    @Test void providerEvidenceWinsOverUntrustedResponseHeaders() throws Exception {
        for (boolean evidence : new boolean[]{false, true}) {
            try (var server = new MockWebServer()) {
                server.enqueue(new MockResponse().setResponseCode(503).setBody("failed")
                        .addHeader("Retry-After", "2").addHeader("X-NanoFaaS-Handler-Executed", "true")); server.start();
                var target = new Target(server.url("/invoke").toString()); target.evidence = evidence;
                var result = new ExternalDispatcher(WebClient.create()).dispatch(task(1000), target).get(2, TimeUnit.SECONDS);
                assertThat(result.handlerExecuted()).isEqualTo(evidence);
                assertThat(result.retryNotBefore()).isNotNull(); assertThat(result.result().success()).isFalse();
                awaitClosed(target);
            }
        }
    }
    @Test void synchronousTransportSetupFailureClosesUnsentReservation() throws Exception {
        var target = new Target("not a valid URI");
        var result = new ExternalDispatcher(WebClient.create()).dispatch(task(1000), target).get(2, TimeUnit.SECONDS);
        assertThat(result.result().success()).isFalse(); awaitClosed(target); assertThat(target.sent.get()).isZero();
    }
    @Test void timeoutDuringBodyAndCallerCancellationCloseExactlyOnce() throws Exception {
        for (boolean cancel : new boolean[]{false, true}) {
            try (var server = new MockWebServer()) {
                server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
                server.enqueue(new MockResponse().setBody("{\"value\":1}").addHeader("Content-Type", "application/json")
                        .setBodyDelay(1, TimeUnit.SECONDS)); server.start();
                var dispatcher = new ExternalDispatcher(WebClient.create());
                // A first request in a fresh JVM spends longer than 100 ms starting the HTTP client,
                // so the deadline fired before the POST was sent: warm the path first (#360).
                dispatcher.dispatch(task(5000), new Target(server.url("/invoke").toString())).get(5, TimeUnit.SECONDS);
                assertThat(server.takeRequest(1, TimeUnit.SECONDS)).isNotNull();
                var target = new Target(server.url("/invoke").toString());
                var future = dispatcher.dispatch(task(cancel ? 2000 : 100), target);
                assertThat(server.takeRequest(1, TimeUnit.SECONDS)).isNotNull();
                if (cancel) future.cancel(true); else assertThat(future.get(2, TimeUnit.SECONDS).result().success()).isFalse();
                awaitClosed(target); assertThat(target.sent.get()).isEqualTo(1);
            }
        }
    }
    /**
     * The reservation must be released when the replica answers, not after the whole completion
     * chain behind the returned future has run: that chain gives the function's capacity back
     * first, and an invocation admitted in between finds the replica still reserved - a 503.
     */
    @Test void theReplicaIsReleasedBeforeTheResultReachesTheRestOfTheControlPlane() throws Exception {
        for (int status : new int[]{200, 500}) {
            try (var server = new MockWebServer()) {
                server.enqueue(new MockResponse().setResponseCode(status).setBody("{\"value\":7}")
                        .addHeader("Content-Type", "application/json"));
                server.start();
                var target = new Target(server.url("/invoke").toString());
                var closedWhenCompleted = new CompletableFuture<Integer>();

                new ExternalDispatcher(WebClient.create()).dispatch(task(1000), target)
                        .whenComplete((result, error) -> closedWhenCompleted.complete(target.closes.get()));

                assertThat(closedWhenCompleted.get(2, TimeUnit.SECONDS)).as("status %d", status).isEqualTo(1);
                awaitClosed(target);
            }
        }
    }

    @Test void aReplicaThatNeverFreedUpIsTheSame503AsNoReplicaAtAll() throws Exception {
        var target = new Target("http://unused.invalid/invoke");
        target.ready = CompletableFuture.failedFuture(
                new RejectedExecutionException("No managed replica freed up within the release grace"));

        var result = new ExternalDispatcher(WebClient.create()).dispatch(task(5000), target).get(2, TimeUnit.SECONDS);

        assertThat(result.result().success()).isFalse();
        assertThat(result.result().statusCode()).isEqualTo(503);
        assertThat(result.result().error().code()).isEqualTo("RUNTIME_HANDLER_SATURATED");
        awaitClosed(target); assertThat(target.sent.get()).isZero();
    }
    /** A replica that stopped being admissible just before the send is the same 503 as no replica. */
    @Test void aReplicaThatStopsBeingAdmissibleBeforeTheSendIsTheSame503() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            var target = new Target(server.url("/invoke").toString());
            target.admissible = false;

            var result = new ExternalDispatcher(WebClient.create()).dispatch(task(5000), target).get(2, TimeUnit.SECONDS);

            assertThat(result.result().statusCode()).isEqualTo(503);
            assertThat(result.result().error().code()).isEqualTo("RUNTIME_HANDLER_SATURATED");
            assertThat(server.getRequestCount()).isZero();
            awaitClosed(target);
        }
    }

    /**
     * The function answered inside its timeout. Checking whether its handler ran comes after that
     * answer, and must not turn it into a timeout that loses what the function said.
     */
    @Test void anAnswerReceivedInTimeIsNotLostToTheExecutionCheck() throws Exception {
        try (var server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
            server.enqueue(new MockResponse().setResponseCode(500).setBody("handler failed")
                    .setHeadersDelay(150, TimeUnit.MILLISECONDS));
            server.start();
            var dispatcher = new ExternalDispatcher(WebClient.create());
            // The 400 ms budget leaves 250 ms past the delayed headers: a first request in a fresh
            // JVM spends that starting the HTTP client, so the path is warmed before (#359).
            dispatcher.dispatch(task(5000), new Target(server.url("/invoke").toString())).get(5, TimeUnit.SECONDS);
            var target = new Target(server.url("/invoke").toString());
            target.evidence = true;
            target.evidenceDelayMs = 330;

            var result = dispatcher.dispatch(task(400), target).get(3, TimeUnit.SECONDS);

            assertThat(result.result().statusCode()).isEqualTo(502);
            assertThat(result.result().error().code()).isEqualTo("EXTERNAL_ERROR");
            assertThat(result.result().error().message()).isEqualTo("handler failed");
            assertThat(result.handlerExecuted()).isTrue();
            awaitClosed(target);
        }
    }

    private static void awaitClosed(Target target) throws Exception {
        assertThat(target.closed.await(1, TimeUnit.SECONDS)).isTrue(); assertThat(target.closes.get()).isEqualTo(1);
    }
    private static InvocationTask task(int timeout) {
        var spec = new FunctionSpec("fn", "image", null, Map.of("NANOFAAS_ONE_SHOT_PROFILE", "true"), null,
                timeout, 2, 10, 3, "http://unused.invalid/invoke", ExecutionMode.DEPLOYMENT, null, null, null);
        return new InvocationTask("execution", "fn", spec, new InvocationRequest("input", null), "key", "trace", Instant.now(), 2, InvocationKind.SYNC);
    }
    private static final class Target implements ManagedInvocationTarget {
        final String endpoint; final AtomicInteger sent = new AtomicInteger(); final AtomicInteger closes = new AtomicInteger();
        final CountDownLatch closed = new CountDownLatch(1); boolean evidence; boolean admissible = true; long evidenceDelayMs;
        CompletionStage<Void> ready = CompletableFuture.completedFuture(null);
        Target(String endpoint) { this.endpoint = endpoint; }
        public CompletionStage<Void> ready() { return ready; }
        public String endpointUrl() { return endpoint; }
        public String replicaId() { return "replica"; }
        public boolean markDispatched() { sent.incrementAndGet(); return admissible; }
        public CompletionStage<Boolean> executionEvidence() {
            return CompletableFuture.supplyAsync(() -> evidence,
                    CompletableFuture.delayedExecutor(evidenceDelayMs, TimeUnit.MILLISECONDS));
        }
        public void close() { closes.incrementAndGet(); closed.countDown(); }
    }
}
