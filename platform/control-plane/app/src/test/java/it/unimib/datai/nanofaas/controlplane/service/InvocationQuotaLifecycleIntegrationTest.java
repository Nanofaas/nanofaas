package it.unimib.datai.nanofaas.controlplane.service;

import it.unimib.datai.nanofaas.controlplane.dispatch.DispatchFixtures;
import it.unimib.datai.nanofaas.controlplane.execution.OverridableExecutionStore;
import it.unimib.datai.nanofaas.controlplane.execution.ExecutionFixtures;
import it.unimib.datai.nanofaas.controlplane.execution.PhysicalInput;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import it.unimib.datai.nanofaas.common.model.ExecutionMode;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.common.model.InvocationRequest;
import it.unimib.datai.nanofaas.common.model.InvocationResult;
import it.unimib.datai.nanofaas.controlplane.capacity.FunctionCapacityRegistry;
import it.unimib.datai.nanofaas.controlplane.capacity.InvocationCapacity;
import it.unimib.datai.nanofaas.controlplaneapi.capacity.InvocationQuotaExceededException;
import it.unimib.datai.nanofaas.controlplane.capacity.WaiterCapacity;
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
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import reactor.core.publisher.Mono;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class InvocationQuotaLifecycleIntegrationTest {
    private static final RetainedInputEstimator.Limits INPUT_LIMITS =
            new RetainedInputEstimator.Limits(12, 128, 1_024, 64 * 1_024);

    @Test
    void newExecutionPublishesCanonicalInputAndTerminalStateWaitsForPhysicalDrain() {
        Fixture fixture = new Fixture(10, 1_000_000);
        var source = it.unimib.datai.nanofaas.controlplane.json.RawJsonReader.read(
                "{\"items\":[\"a\",\"b\"]}".getBytes(java.nio.charset.StandardCharsets.UTF_8));

        var lookup = fixture.factory.createOrReuseExecution(
                "fn", spec(), new InvocationRequest(source, Map.of()), null, "trace", InvocationKind.SYNC);
        ExecutionRecord executionRecord = lookup.executionRecord();
        long canonicalBytes = fixture.capacity.inputReservedGlobally();

        assertThat(fixture.capacity.executionReservedGlobally()).isOne();
        assertThat(canonicalBytes).isPositive();
        // Immutable text: what is retained is what arrived, with no second representation.
        assertThat(executionRecord.task().request().input()).isSameAs(source);

        PhysicalInput physical = executionRecord.openPhysicalInput(executionRecord.task());
        assertThat(physical.task().request().input()).isSameAs(source);
        assertThat(fixture.capacity.inputReservedGlobally()).isEqualTo(canonicalBytes);

        executionRecord.markSuccess("ok");
        fixture.store.settle(executionRecord);
        assertThat(fixture.capacity.executionReservedGlobally()).isZero();
        assertThat(fixture.capacity.inputReservedGlobally()).isEqualTo(canonicalBytes);

        physical.close();
        assertThat(fixture.capacity.inputReservedGlobally()).isZero();
    }

    @Test
    void replayAndRetryReuseTheExistingCanonicalReservation() {
        Fixture fixture = new Fixture(10, 1_000_000);
        InvocationRequest request = new InvocationRequest(
                it.unimib.datai.nanofaas.controlplane.json.RawJsonReader.read("[\"payload\"]".getBytes(java.nio.charset.StandardCharsets.UTF_8)), Map.of());
        var first = fixture.factory.createOrReuseExecution(
                "fn", spec(), request, "same", "trace-1", InvocationKind.SYNC);
        first.publishAdmission();
        long retained = fixture.capacity.inputReservedGlobally();

        var replay = fixture.factory.createOrReuseExecution(
                "fn", spec(), request, "same", "trace-2", InvocationKind.SYNC);
        assertThat(replay.isNew()).isFalse();
        assertThat(fixture.capacity.executionReservedGlobally()).isOne();
        assertThat(fixture.capacity.inputReservedGlobally()).isEqualTo(retained);

        ExecutionRecord executionRecord = first.executionRecord();
        var firstAttempt = executionRecord.openPhysicalInput(executionRecord.task());
        firstAttempt.close();
        var retryAttempt = executionRecord.openPhysicalInput(executionRecord.task());
        assertThat(fixture.capacity.executionReservedGlobally()).isOne();
        assertThat(fixture.capacity.inputReservedGlobally()).isEqualTo(retained);
        retryAttempt.close();

        executionRecord.markSuccess("ok");
        fixture.store.settle(executionRecord);
        assertThat(fixture.capacity.inputReservedGlobally()).isZero();
    }

    @Test
    void storePublicationFailureRollsBackBothReservations() {
        FunctionCapacityRegistry generations = new FunctionCapacityRegistry();
        generations.register("fn", 1);
        InvocationCapacity capacity = new InvocationCapacity(generations, 10, 10, 1_000_000, 1_000_000, 16);
        ExecutionStore failingStore = new OverridableExecutionStore() {
            @Override
            public void put(ExecutionRecord ignored) {
                throw new IllegalStateException("publication failed");
            }
        };
        InvocationExecutionFactory factory = ServiceFixtures.factory(failingStore, new Metrics(new SimpleMeterRegistry(), new FunctionCapacityRegistry()),
                capacity, INPUT_LIMITS);

        var spec = spec();
        var request = new InvocationRequest(it.unimib.datai.nanofaas.controlplane.json.RawJsonReader.read("[\"x\"]".getBytes(java.nio.charset.StandardCharsets.UTF_8)), Map.of());
        assertThatThrownBy(() -> factory.createOrReuseExecution(
                "fn", spec, request, null, null, InvocationKind.SYNC))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("publication failed");
        assertThat(capacity.executionReservedGlobally()).isZero();
        assertThat(capacity.inputReservedGlobally()).isZero();
    }

    @Test
    void enqueueAbandonmentRollsBackPublishedRecordReservations() {
        Fixture fixture = new Fixture(10, 1_000_000);
        var lookup = fixture.factory.createOrReuseExecution(
                "fn", spec(), new InvocationRequest("payload", Map.of()), "key", null, InvocationKind.SYNC);

        assertThatThrownBy(() -> InvocationEnqueueSupport.admitIfNew(
                lookup, () -> { throw new IllegalStateException("queue failed"); }))
                .isInstanceOf(IllegalStateException.class);
        assertThat(fixture.capacity.executionReservedGlobally()).isZero();
        assertThat(fixture.capacity.inputReservedGlobally()).isZero();
        assertThat(fixture.store.getOrNull(lookup.executionRecord().executionId())).isNull();
    }

    @Test
    void nonCooperativeLocalWorkKeepsInputChargedAfterAdministrativeTerminalUntilRawDrain() {
        Fixture fixture = new Fixture(10, 1_000_000);
        CompletableFuture<DispatchResult> rawWork = new CompletableFuture<>();
        LocalDispatcher local = new LocalDispatcher() {
            @Override
            public CompletableFuture<DispatchResult> dispatch(
                    it.unimib.datai.nanofaas.executionruntimeapi.InvocationTask task) {
                assertThat(task.request().input()).hasToString("[\"x\"]");
                return rawWork;
            }
        };
        ExecutionCompletionHandler handler = ServiceFixtures.completionHandler(
                fixture.store, null, DispatchFixtures.router(local, null),
                new Metrics(new SimpleMeterRegistry(), new FunctionCapacityRegistry()), null, fixture.generations);
        var lookup = fixture.factory.createOrReuseExecution(
                "fn", spec(), new InvocationRequest(it.unimib.datai.nanofaas.controlplane.json.RawJsonReader.read("[\"x\"]".getBytes(java.nio.charset.StandardCharsets.UTF_8)), Map.of()),
                null, null, InvocationKind.SYNC);
        ExecutionRecord executionRecord = lookup.executionRecord();
        long canonicalBytes = fixture.capacity.inputReservedGlobally();

        handler.dispatchDirect(executionRecord.task());
        assertThat(fixture.capacity.inputReservedGlobally()).isEqualTo(canonicalBytes);

        ExecutionFixtures.timeOut(executionRecord);
        fixture.store.settle(executionRecord);
        assertThat(fixture.capacity.executionReservedGlobally()).isZero();
        assertThat(fixture.capacity.inputReservedGlobally()).isEqualTo(canonicalBytes);

        rawWork.complete(DispatchResult.warm(
                it.unimib.datai.nanofaas.common.model.InvocationResult.success("late")));
        assertThat(fixture.capacity.inputReservedGlobally()).isZero();
    }

    @Test
    void pendingOffloadKeepsInputChargedAfterAdministrativeTerminalUntilRemoteDrain() {
        Fixture fixture = new Fixture(10, 1_000_000);
        CompletableFuture<InvocationResult> remote = new CompletableFuture<>();
        InvocationRouter gateway = mock(InvocationRouter.class);
        when(gateway.enabled()).thenReturn(true);
        when(gateway.shouldOffloadEagerly(any())).thenReturn(true);
        when(gateway.targetUrl(any())).thenReturn("http://remote");
        when(gateway.invokeRemote(any(), any(), any(), anyInt())).thenReturn(Mono.fromFuture(remote));
        ExecutionCompletionHandler handler = ServiceFixtures.completionHandler(
                fixture.store, null, DispatchFixtures.router(new LocalDispatcher(), null),
                new Metrics(new SimpleMeterRegistry(), new FunctionCapacityRegistry()), null, fixture.generations);
        ReactiveInvocationCoordinator coordinator = new ReactiveInvocationCoordinator(
                null, new Metrics(new SimpleMeterRegistry(), new FunctionCapacityRegistry()), null, gateway, handler,
                new InvocationResponseMapper(), new WaiterCapacity(fixture.generations, 10_000, 1_000));
        var lookup = fixture.factory.createOrReuseExecution(
                "fn", spec(), new InvocationRequest(it.unimib.datai.nanofaas.controlplane.json.RawJsonReader.read("[\"x\"]".getBytes(java.nio.charset.StandardCharsets.UTF_8)), Map.of()),
                null, null, InvocationKind.SYNC);
        ExecutionRecord executionRecord = lookup.executionRecord();
        long canonicalBytes = fixture.capacity.inputReservedGlobally();

        coordinator.invoke(lookup, spec(), 10_000, OffloadContext.none());
        assertThat(fixture.capacity.inputReservedGlobally()).isEqualTo(canonicalBytes);

        ExecutionFixtures.timeOut(executionRecord);
        fixture.store.settle(executionRecord);
        assertThat(fixture.capacity.inputReservedGlobally()).isEqualTo(canonicalBytes);

        remote.complete(InvocationResult.success("late"));
        assertThat(fixture.capacity.inputReservedGlobally()).isZero();
    }

    @Test
    void repeatedInputSaturationDoesNotGrowReservations() {
        InvocationRequest request = new InvocationRequest(
                it.unimib.datai.nanofaas.controlplane.json.RawJsonReader.read("[\"bounded-payload\"]".getBytes(java.nio.charset.StandardCharsets.UTF_8)), Map.of());
        long retained = ((it.unimib.datai.nanofaas.controlplane.input.RetainedInputEstimator.Measured) new it.unimib.datai.nanofaas.controlplane.input.RetainedInputEstimator(INPUT_LIMITS).estimate(request.input())).retainedBytes();
        Fixture fixture = new Fixture(10, retained);
        var admitted = fixture.factory.createOrReuseExecution(
                "fn", spec(), request, null, null, InvocationKind.SYNC);

        var spec = spec();
        for (int attempt = 0; attempt < 1_000; attempt++) {
            assertThatThrownBy(() -> fixture.factory.createOrReuseExecution(
                    "fn", spec, request, null, null, InvocationKind.SYNC))
                    .isInstanceOf(InvocationQuotaExceededException.class)
                    .extracting("resource")
                    .isEqualTo(InvocationQuotaExceededException.Resource.INPUT);
        }
        assertThat(fixture.capacity.executionReservedGlobally()).isOne();
        assertThat(fixture.capacity.inputReservedGlobally()).isEqualTo(retained);

        admitted.abandonAdmission();
        assertThat(fixture.capacity.executionReservedGlobally()).isZero();
        assertThat(fixture.capacity.inputReservedGlobally()).isZero();
    }

    @Test
    void oldGenerationPhysicalDrainCannotReleaseNewGenerationInput() {
        Fixture fixture = new Fixture(10, 1_000_000);
        InvocationRequest request = new InvocationRequest(
                it.unimib.datai.nanofaas.controlplane.json.RawJsonReader.read("[\"payload\"]".getBytes(java.nio.charset.StandardCharsets.UTF_8)), Map.of());
        var oldLookup = fixture.factory.createOrReuseExecution(
                "fn", spec(), request, null, null, InvocationKind.SYNC);
        ExecutionRecord oldRecord = oldLookup.executionRecord();
        long oneCanonical = fixture.capacity.inputReservedGlobally();
        PhysicalInput oldPhysical = oldRecord.openPhysicalInput(oldRecord.task());

        fixture.generations.remove("fn");
        fixture.generations.register("fn", 1);
        var currentLookup = fixture.factory.createOrReuseExecution(
                "fn", spec(), request, null, null, InvocationKind.SYNC);
        ExecutionRecord currentRecord = currentLookup.executionRecord();

        oldRecord.markSuccess("old");
        fixture.store.settle(oldRecord);
        assertThat(fixture.capacity.executionReservedForFunction("fn")).isOne();
        assertThat(fixture.capacity.inputReservedForFunction("fn")).isEqualTo(oneCanonical * 2);

        oldPhysical.close();
        assertThat(fixture.capacity.executionReservedForFunction("fn")).isOne();
        assertThat(fixture.capacity.inputReservedForFunction("fn")).isEqualTo(oneCanonical);

        currentRecord.markSuccess("current");
        fixture.store.settle(currentRecord);
        assertThat(fixture.capacity.executionReservedForFunction("fn")).isZero();
        assertThat(fixture.capacity.inputReservedForFunction("fn")).isZero();
    }

    @Test
    void synchronousOffloadFailureClosesPhysicalAndAdmissionReservations() {
        Fixture fixture = new Fixture(10, 1_000_000);
        InvocationRouter gateway = mock(InvocationRouter.class);
        when(gateway.enabled()).thenReturn(true);
        when(gateway.shouldOffloadEagerly(any())).thenReturn(true);
        when(gateway.targetUrl(any())).thenReturn("http://remote");
        when(gateway.invokeRemote(any(), any(), any(), anyInt()))
                .thenThrow(new IllegalStateException("submit failed"));
        ExecutionCompletionHandler handler = ServiceFixtures.completionHandler(
                fixture.store, null, DispatchFixtures.router(new LocalDispatcher(), null),
                new Metrics(new SimpleMeterRegistry(), new FunctionCapacityRegistry()), null, fixture.generations);
        ReactiveInvocationCoordinator coordinator = new ReactiveInvocationCoordinator(
                null, new Metrics(new SimpleMeterRegistry(), new FunctionCapacityRegistry()), null, gateway, handler,
                new InvocationResponseMapper(), new WaiterCapacity(fixture.generations, 10_000, 1_000));
        var lookup = fixture.factory.createOrReuseExecution(
                "fn", spec(), new InvocationRequest(it.unimib.datai.nanofaas.controlplane.json.RawJsonReader.read("[\"x\"]".getBytes(java.nio.charset.StandardCharsets.UTF_8)), Map.of()),
                null, null, InvocationKind.SYNC);

        var response = coordinator.invoke(lookup, spec(), 10_000, OffloadContext.none());
        assertThatThrownBy(response::block)
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("submit failed");
        assertThat(fixture.capacity.executionReservedGlobally()).isZero();
        assertThat(fixture.capacity.inputReservedGlobally()).isZero();
        assertThat(fixture.store.getOrNull(lookup.executionRecord().executionId())).isNull();
    }

    @Test
    void administrativelySettledQueueEntryKeepsCanonicalInputUntilTheEntryIsRemoved() {
        Fixture fixture = new Fixture(10, 1_000_000);
        var lookup = fixture.factory.createOrReuseExecution(
                "fn", spec(), new InvocationRequest(it.unimib.datai.nanofaas.controlplane.json.RawJsonReader.read("[\"queued\"]".getBytes(java.nio.charset.StandardCharsets.UTF_8)), Map.of()),
                null, null, InvocationKind.SYNC);
        ExecutionRecord executionRecord = lookup.executionRecord();
        var queuedTask = executionRecord.prepareForQueue();
        long retained = fixture.capacity.inputReservedGlobally();

        ExecutionFixtures.timeOut(executionRecord);
        fixture.store.settle(executionRecord);
        assertThat(fixture.store.getOrNull(executionRecord.executionId())).isNull();
        assertThat(fixture.capacity.executionReservedGlobally()).isZero();
        assertThat(fixture.capacity.inputReservedGlobally()).isEqualTo(retained);

        queuedTask.releaseQueuedInput();
        assertThat(fixture.capacity.inputReservedGlobally()).isZero();
    }

    private static FunctionSpec spec() {
        return new FunctionSpec("fn", "image", null, Map.of(), null,
                1_000, 1, 10, 1, null, ExecutionMode.LOCAL, null, null, null);
    }

    private static final class Fixture {
        private final ExecutionStore store = ExecutionFixtures.store();
        private final FunctionCapacityRegistry generations = new FunctionCapacityRegistry();
        private final InvocationCapacity capacity;
        private final InvocationExecutionFactory factory;

        private Fixture(long executions, long inputBytes) {
            generations.register("fn", 1);
            capacity = new InvocationCapacity(
                    generations, executions, executions, inputBytes, inputBytes, 16);
            factory = ServiceFixtures.factory(store, new Metrics(new SimpleMeterRegistry(), new FunctionCapacityRegistry()),
                    capacity, INPUT_LIMITS);
        }
    }
}
