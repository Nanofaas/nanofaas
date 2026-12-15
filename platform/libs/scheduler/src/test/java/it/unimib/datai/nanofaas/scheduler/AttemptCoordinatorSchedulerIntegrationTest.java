package it.unimib.datai.nanofaas.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import it.unimib.datai.nanofaas.common.model.ExecutionMode;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.common.model.InvocationRequest;
import it.unimib.datai.nanofaas.common.model.InvocationResult;
import it.unimib.datai.nanofaas.controlplane.capacity.FunctionCapacityRegistry;
import it.unimib.datai.nanofaas.controlplane.dispatch.DispatchResult;
import it.unimib.datai.nanofaas.controlplane.execution.ExecutionFixtures;
import it.unimib.datai.nanofaas.execution.AttemptFixtures;
import it.unimib.datai.nanofaas.execution.AttemptHandle;
import it.unimib.datai.nanofaas.execution.AttemptObserver;
import it.unimib.datai.nanofaas.execution.AttemptTransport;
import it.unimib.datai.nanofaas.executionruntimeapi.InvocationKind;
import it.unimib.datai.nanofaas.executionruntimeapi.InvocationTask;
import it.unimib.datai.nanofaas.executionruntimeapi.SchedulingIndex;
import it.unimib.datai.nanofaas.executionruntimeapi.SchedulingStrategy;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

class AttemptCoordinatorSchedulerIntegrationTest {
    // The strategy switch happens after the logical outcome and before physical drain.
    @Test
    void logicalOutcomeDoesNotReleasePhysicalOwnershipAcrossAStrategySwitch() {
        var store = ExecutionFixtures.store();
        var capacity = new FunctionCapacityRegistry();
        var spec = new FunctionSpec("fn", "test-image", null, null, null,
                30000, 1, 10, 0, null, ExecutionMode.EXTERNAL, null, null, null);
        var task = new InvocationTask("e1", "fn", spec, new InvocationRequest("payload", null),
                null, null, Instant.now(), 1, InvocationKind.SYNC);
        store.put(ExecutionFixtures.record("e1", task));
        capacity.register("fn", 1);
        var lease = capacity.tryAcquireLease(capacity.activeGeneration("fn"), () -> {});
        var outcome = new CompletableFuture<DispatchResult>();
        var drained = new CompletableFuture<Void>();
        AttemptTransport transport = ignored -> new AttemptHandle(outcome, drained, mock(Future.class));
        var coordinator = AttemptFixtures.coordinator(store, capacity, (_, _, _) -> false,
                transport, mock(AttemptObserver.class));
        coordinator.dispatch(task.withDispatchLease(lease));

        var engine = new SchedulerEngine(new PendingWorkStore(64),
                new StrategyRegistry(List.of(fakeStrategy("per-function"), fakeStrategy("shared-queue"))),
                "per-function", mock(EngineDispatch.class), mock(EngineReadiness.class),
                generation -> true, Clock.systemUTC(), System::nanoTime);

        outcome.complete(DispatchResult.warm(InvocationResult.success("ok")));
        engine.switchTo("shared-queue");
        assertThat(lease.isReleased()).isFalse();
        assertThat(capacity.inFlight("fn")).isEqualTo(1);
        drained.complete(null);
        assertThat(lease.isReleased()).isTrue();
        assertThat(capacity.inFlight("fn")).isZero();
    }

    private static SchedulingStrategy fakeStrategy(String id) {
        SchedulingStrategy strategy = mock(SchedulingStrategy.class);
        when(strategy.id()).thenReturn(id);
        when(strategy.newIndex()).thenAnswer(invocation -> mock(SchedulingIndex.class));
        return strategy;
    }
}
