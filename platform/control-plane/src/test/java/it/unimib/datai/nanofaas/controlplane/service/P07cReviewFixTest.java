package it.unimib.datai.nanofaas.controlplane.service;

import it.unimib.datai.nanofaas.controlplane.dispatch.DispatchFixtures;
import it.unimib.datai.nanofaas.controlplane.execution.ExecutionFixtures;
import com.github.benmanes.caffeine.cache.Ticker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import it.unimib.datai.nanofaas.common.model.ExecutionMode;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.common.model.InvocationRequest;
import it.unimib.datai.nanofaas.common.model.InvocationResult;
import it.unimib.datai.nanofaas.common.model.OffloadPolicy;
import it.unimib.datai.nanofaas.common.model.RuntimeMode;
import it.unimib.datai.nanofaas.controlplane.capacity.FunctionCapacityRegistry;
import it.unimib.datai.nanofaas.controlplane.capacity.InvocationCapacity;
import it.unimib.datai.nanofaas.controlplaneapi.capacity.InvocationQuotaExceededException;
import it.unimib.datai.nanofaas.controlplane.capacity.WaiterCapacity;
import it.unimib.datai.nanofaas.controlplane.config.ExecutionStoreProperties;
import it.unimib.datai.nanofaas.controlplane.dispatch.DispatchResult;
import it.unimib.datai.nanofaas.controlplane.dispatch.DispatcherRouter;
import it.unimib.datai.nanofaas.controlplane.dispatch.LocalDispatcher;
import it.unimib.datai.nanofaas.controlplane.execution.ExecutionRecord;
import it.unimib.datai.nanofaas.controlplane.execution.ExecutionStore;
import it.unimib.datai.nanofaas.controlplane.execution.IdempotencyStore;
import it.unimib.datai.nanofaas.controlplane.input.RetainedInputEstimator;
import it.unimib.datai.nanofaas.controlplaneapi.routing.OffloadContext;
import it.unimib.datai.nanofaas.controlplaneapi.routing.InvocationRouter;
import it.unimib.datai.nanofaas.executionruntimeapi.InvocationKind;
import it.unimib.datai.nanofaas.executionruntimeapi.InvocationTask;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class P07cReviewFixTest {
    private static final RetainedInputEstimator.Limits INPUT_LIMITS =
            new RetainedInputEstimator.Limits(12, 128, 1_024, 64 * 1_024);

    @Test
    void cancellationBeforeDeploymentWakeUpKeepsPhysicalInputUntilReadinessReallyDrains() {
        AtomicLong tickerNanos = new AtomicLong();
        Fixture fixture = new Fixture(tickerNanos, 1_000_000);
        CompletableFuture<Void> readiness = new CompletableFuture<>();
        DeploymentWakeUpGate gate = mock(DeploymentWakeUpGate.class);
        when(gate.ensureReady(any())).thenReturn(readiness);
        DispatcherRouter router = mock(DispatcherRouter.class);
        ExecutionCompletionHandler handler = fixture.handler(router, gate);
        ExecutionRecord executionRecord = fixture.newLookup(deploymentSpec()).executionRecord();
        long canonicalBytes = fixture.capacity.inputReservedGlobally();

        handler.dispatchDirect(executionRecord.task());
        assertThat(fixture.capacity.inputReservedGlobally()).isEqualTo(canonicalBytes);

        fixture.expire(executionRecord);

        assertThat(fixture.capacity.inputReservedGlobally())
                .as("the pending readiness callback still captures the physical request")
                .isEqualTo(canonicalBytes);
        verify(router, never()).dispatchExternal(any());

        readiness.complete(null);
        await().atMost(Duration.ofSeconds(3)).untilAsserted(() ->
                assertThat(fixture.capacity.inputReservedGlobally()).isZero());
        verify(router, never()).dispatchExternal(any());
    }

    @Test
    void canceledDeploymentWaitsForANonCooperativeTransportToReallyComplete() {
        AtomicLong tickerNanos = new AtomicLong();
        Fixture fixture = new Fixture(tickerNanos, 1_000_000);
        DeploymentWakeUpGate gate = mock(DeploymentWakeUpGate.class);
        when(gate.ensureReady(any())).thenReturn(CompletableFuture.completedFuture(null));
        NonCooperativeFuture<DispatchResult> transport = new NonCooperativeFuture<>();
        DispatcherRouter router = mock(DispatcherRouter.class);
        when(router.dispatchExternal(any())).thenReturn(transport);
        ExecutionCompletionHandler handler = fixture.handler(router, gate);
        ExecutionRecord executionRecord = fixture.newLookup(deploymentSpec()).executionRecord();
        long canonicalBytes = fixture.capacity.inputReservedGlobally();

        handler.dispatchDirect(executionRecord.task());
        fixture.expire(executionRecord);

        assertThat(transport.cancelRequested).isTrue();
        assertThat(fixture.capacity.inputReservedGlobally())
                .as("logical cancellation is not proof that transport stopped retaining the request")
                .isEqualTo(canonicalBytes);

        transport.complete(DispatchResult.warm(InvocationResult.success("late")));
        await().atMost(Duration.ofSeconds(3)).untilAsserted(() ->
                assertThat(fixture.capacity.inputReservedGlobally()).isZero());
    }

    @Test
    void canceledOffloadKeepsPhysicalInputUntilTheRawRemotePublisherCompletes() {
        AtomicLong tickerNanos = new AtomicLong();
        Fixture fixture = new Fixture(tickerNanos, 1_000_000);
        NonCooperativeFuture<InvocationResult> remote = new NonCooperativeFuture<>();
        InvocationRouter gateway = mock(InvocationRouter.class);
        when(gateway.enabled()).thenReturn(true);
        when(gateway.shouldOffloadEagerly(any())).thenReturn(true);
        when(gateway.targetUrl(any())).thenReturn("http://remote");
        when(gateway.invokeRemote(any(), any(), any(), anyInt())).thenReturn(Mono.fromFuture(remote));
        ExecutionCompletionHandler handler = fixture.handler(mock(DispatcherRouter.class), null);
        ReactiveInvocationCoordinator coordinator = new ReactiveInvocationCoordinator(
                null, fixture.metrics, null, gateway, handler, new InvocationResponseMapper(), fixture.waiters());
        FunctionSpec spec = offloadSpec();
        InvocationExecutionFactory.ExecutionLookup lookup = fixture.newLookup(spec);
        ExecutionRecord executionRecord = lookup.executionRecord();
        long canonicalBytes = fixture.capacity.inputReservedGlobally();

        coordinator.invoke(lookup, spec, 10_000, OffloadContext.none()).subscribe();
        assertThat(fixture.capacity.inputReservedGlobally()).isEqualTo(canonicalBytes);

        fixture.expire(executionRecord);

        assertThat(fixture.capacity.inputReservedGlobally())
                .as("canceling the local outcome must not masquerade as remote drain")
                .isEqualTo(canonicalBytes);

        remote.complete(InvocationResult.success("late"));
        await().atMost(Duration.ofSeconds(3)).untilAsserted(() ->
                assertThat(fixture.capacity.inputReservedGlobally()).isZero());
    }

    @Test
    void synchronousDispatchErrorRollsBackAdmissionAndBothQuotaDimensions() {
        Fixture fixture = new Fixture(new AtomicLong(), 1_000_000);
        DispatcherRouter router = DispatchFixtures.router(new LocalDispatcher() {
            @Override
            public CompletableFuture<DispatchResult> dispatch(
                    it.unimib.datai.nanofaas.executionruntimeapi.InvocationTask task) {
                throw new AssertionError("dispatcher failed");
            }
        }, null);
        ExecutionCompletionHandler handler = fixture.handler(router, null);
        ReactiveInvocationCoordinator coordinator = new ReactiveInvocationCoordinator(
                null, fixture.metrics, null, null, handler, new InvocationResponseMapper(), fixture.waiters());
        FunctionSpec spec = localSpec();
        InvocationExecutionFactory.ExecutionLookup lookup = fixture.newLookup(spec);

        assertThatThrownBy(() -> coordinator.invoke( // NOSONAR (java:S5778): invoke() itself throws synchronously on this path
                lookup, spec, 10_000, OffloadContext.none()).block())
                .isInstanceOf(AssertionError.class)
                .hasMessage("dispatcher failed");
        assertThat(fixture.store.getOrNull(lookup.executionRecord().executionId())).isNull();
        assertThat(fixture.capacity.executionReservedGlobally()).isZero();
        assertThat(fixture.capacity.inputReservedGlobally()).isZero();
    }

    @Test
    void lateOldGenerationOffloadDoesNotUpdateReplacementMetrics() {
        Fixture fixture = new Fixture(new AtomicLong(), 1_000_000);
        NonCooperativeFuture<InvocationResult> remote = new NonCooperativeFuture<>();
        InvocationRouter gateway = mock(InvocationRouter.class);
        when(gateway.enabled()).thenReturn(true);
        when(gateway.shouldOffloadEagerly(any())).thenReturn(true);
        when(gateway.targetUrl(any())).thenReturn("http://remote");
        when(gateway.invokeRemote(any(), any(), any(), anyInt())).thenReturn(Mono.fromFuture(remote));
        ExecutionCompletionHandler handler = fixture.handler(mock(DispatcherRouter.class), null);
        ReactiveInvocationCoordinator coordinator = new ReactiveInvocationCoordinator(
                null, fixture.metrics, null, gateway, handler, new InvocationResponseMapper(), fixture.waiters());
        FunctionSpec spec = offloadSpec();
        InvocationExecutionFactory.ExecutionLookup lookup = fixture.newLookup(spec);

        coordinator.invoke(lookup, spec, 10_000, OffloadContext.none()).subscribe();
        fixture.generations.remove("fn");
        fixture.metrics.removeFunction("fn");
        fixture.generations.register("fn", 1);
        fixture.metrics.registerFunction("fn");

        remote.complete(InvocationResult.success("late"));

        await().atMost(Duration.ofSeconds(3)).untilAsserted(() ->
                assertThat(lookup.executionRecord().completion()).isDone());
        assertThat(fixture.meterRegistry.get("function_success_total")
                .tag("function", "fn").counter().count()).isZero();
        assertThat(fixture.meterRegistry.get("function_error_total")
                .tag("function", "fn").counter().count()).isZero();
    }

    @Test
    void lateOldGenerationOffloadFailureDoesNotUpdateReplacementMetrics() {
        Fixture fixture = new Fixture(new AtomicLong(), 1_000_000);
        CompletableFuture<InvocationResult> remote = new CompletableFuture<>();
        InvocationRouter gateway = mock(InvocationRouter.class);
        when(gateway.enabled()).thenReturn(true);
        when(gateway.shouldOffloadEagerly(any())).thenReturn(true);
        when(gateway.targetUrl(any())).thenReturn("http://remote");
        when(gateway.invokeRemote(any(), any(), any(), anyInt())).thenReturn(Mono.fromFuture(remote));
        ExecutionCompletionHandler handler = fixture.handler(mock(DispatcherRouter.class), null);
        ReactiveInvocationCoordinator coordinator = new ReactiveInvocationCoordinator(
                null, fixture.metrics, null, gateway, handler, new InvocationResponseMapper(), fixture.waiters());
        FunctionSpec spec = offloadSpec();
        InvocationExecutionFactory.ExecutionLookup lookup = fixture.newLookup(spec);

        coordinator.invoke(lookup, spec, 10_000, OffloadContext.none()).subscribe();
        fixture.generations.remove("fn");
        fixture.metrics.removeFunction("fn");
        fixture.generations.register("fn", 1);
        fixture.metrics.registerFunction("fn");

        remote.completeExceptionally(new it.unimib.datai.nanofaas.controlplaneapi.routing.RemoteInvocationException(
                "http://remote", false, "late failure"));

        await().atMost(Duration.ofSeconds(3)).untilAsserted(() ->
                assertThat(lookup.executionRecord().completion()).isDone());
        assertThat(fixture.meterRegistry.get("function_success_total")
                .tag("function", "fn").counter().count()).isZero();
        assertThat(fixture.meterRegistry.get("function_error_total")
                .tag("function", "fn").counter().count()).isZero();
    }

    @Test
    void retryKeepsTheLogicalAdmissionsGenerationIdentity() {
        Fixture fixture = new Fixture(new AtomicLong(), 1_000_000);
        ExecutionRecord executionRecord = fixture.newLookup(localSpec()).executionRecord();
        var admittedGeneration = executionRecord.currentGeneration();
        InvocationTask first = executionRecord.task();
        InvocationTask retry = new InvocationTask(
                first.executionId(), first.functionName(), first.functionSpec(), first.request(),
                null, first.traceId(), first.enqueuedAt(), first.attempt() + 1, first.kind());

        executionRecord.resetForRetry(retry);

        assertThat(executionRecord.currentGeneration()).isEqualTo(admittedGeneration);
    }

    private static FunctionSpec deploymentSpec() {
        return new FunctionSpec("fn", "image", List.of(), Map.of(), null,
                60_000, 1, 10, 0, "http://deployment", ExecutionMode.DEPLOYMENT,
                RuntimeMode.HTTP, null, null, null);
    }

    private static FunctionSpec offloadSpec() {
        return new FunctionSpec("fn", "image", List.of(), Map.of(), null,
                60_000, 1, 10, 0, null, ExecutionMode.LOCAL,
                RuntimeMode.HTTP, null, null, null,
                new OffloadPolicy(true, "http://remote", "always"));
    }

    private static FunctionSpec localSpec() {
        return new FunctionSpec("fn", "image", List.of(), Map.of(), null,
                60_000, 1, 10, 0, null, ExecutionMode.LOCAL,
                null, null, null, null);
    }

    private static InvocationRequest request() {
        return new InvocationRequest(it.unimib.datai.nanofaas.controlplane.json.RawJsonReader.read("[\"payload\"]".getBytes(java.nio.charset.StandardCharsets.UTF_8)), Map.of());
    }

    private static final class Fixture {
        private final AtomicLong tickerNanos;
        private final ExecutionStore store;
        private final FunctionCapacityRegistry generations = new FunctionCapacityRegistry();
        private final InvocationCapacity capacity;
        private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        private final Metrics metrics = new Metrics(meterRegistry, generations);
        private final InvocationExecutionFactory factory;

        private Fixture(AtomicLong tickerNanos, long canonicalInputBytes) {
            this.tickerNanos = tickerNanos;
            this.store = ExecutionFixtures.store(new ExecutionStoreProperties(
                    Duration.ofMinutes(5), Duration.ofMinutes(30), Duration.ofSeconds(30),
                    100, 100, 11600), (Ticker) tickerNanos::get);
            generations.register("fn", 1);
            metrics.registerFunction("fn");
            capacity = new InvocationCapacity(
                    generations, 10, 10,
                    canonicalInputBytes, canonicalInputBytes, 16);
            factory = ServiceFixtures.factory(store, metrics, capacity, INPUT_LIMITS);
        }

        private ExecutionCompletionHandler handler(DispatcherRouter router, DeploymentWakeUpGate gate) {
            return ServiceFixtures.completionHandler(store, null, router, metrics, gate, generations);
        }

        private WaiterCapacity waiters() {
            return new WaiterCapacity(generations, 10_000, 1_000);
        }

        private InvocationExecutionFactory.ExecutionLookup newLookup(FunctionSpec spec) {
            return factory.createOrReuseExecution("fn", spec,
                    request(),
                    null, null, InvocationKind.SYNC);
        }

        private void expire(ExecutionRecord executionRecord) {
            tickerNanos.set(Duration.ofMinutes(31).toNanos());
            ExecutionFixtures.inFlight(store);
            await().atMost(Duration.ofSeconds(3)).untilAsserted(() ->
                    assertThat(executionRecord.completion()).isDone());
        }
    }

    private static final class NonCooperativeFuture<T> extends CompletableFuture<T> {
        private boolean cancelRequested;

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            cancelRequested = true;
            return false;
        }
    }
}
