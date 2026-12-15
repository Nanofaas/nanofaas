package it.unimib.datai.nanofaas.controlplane.service;

import it.unimib.datai.nanofaas.executionruntimeapi.RetryScheduler;
import it.unimib.datai.nanofaas.controlplane.execution.ExecutionFixtures;
import it.unimib.datai.nanofaas.common.model.ExecutionMode;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.common.model.InvocationRequest;
import it.unimib.datai.nanofaas.common.model.InvocationResult;
import it.unimib.datai.nanofaas.controlplane.capacity.FunctionCapacityRegistry;
import it.unimib.datai.nanofaas.controlplane.dispatch.DispatchResult;
import it.unimib.datai.nanofaas.controlplane.dispatch.DispatcherRouter;
import it.unimib.datai.nanofaas.controlplane.execution.ExecutionRecord;
import it.unimib.datai.nanofaas.controlplane.execution.ExecutionState;
import it.unimib.datai.nanofaas.controlplane.execution.ExecutionStore;
import it.unimib.datai.nanofaas.executionruntimeapi.InvocationKind;
import it.unimib.datai.nanofaas.executionruntimeapi.InvocationTask;
import it.unimib.datai.nanofaas.executionruntimeapi.SchedulingIndex;
import it.unimib.datai.nanofaas.executionruntimeapi.SchedulingStrategy;
import it.unimib.datai.nanofaas.scheduler.EngineDispatch;
import it.unimib.datai.nanofaas.scheduler.PendingWorkStore;
import it.unimib.datai.nanofaas.scheduler.SchedulerEngine;
import it.unimib.datai.nanofaas.scheduler.StrategyRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Where the next attempt is published. It is prepared under the execution record's monitor and
 * published after the monitor is released, so the publication may walk into a scheduler's own
 * gate without ever creating a {@code record -> gate -> record} cycle. Republishing an attempt
 * is also not a second user-facing admission: the execution was admitted once, at invoke.
 */
class ExecutionCompletionRetryPublicationTest {

    private static final FunctionSpec SPEC = new FunctionSpec("fn", "test-image", null, null, null,
            30_000, 4, 100, 3, null, ExecutionMode.EXTERNAL, null, null, null);

    private ExecutionStore store;
    private Metrics metrics;

    @BeforeEach
    void setUp() {
        store = ExecutionFixtures.store();
        metrics = mock(Metrics.class);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        Timer timer = Timer.builder("test").register(registry);
        lenient().when(metrics.timers(anyString()))
                .thenReturn(new Metrics.FunctionTimers(timer, timer, timer, timer));
    }

    private ExecutionRecord seed(String executionId) {
        InvocationTask task = new InvocationTask(executionId, SPEC.name(), SPEC,
                new InvocationRequest("payload", null), null, null, Instant.now(), 1, InvocationKind.ASYNC);
        ExecutionRecord executionRecord = ExecutionFixtures.record(executionId, task);
        store.put(executionRecord);
        return executionRecord;
    }

    private ExecutionCompletionHandler handlerPublishingWith(RetryScheduler enqueuer) {
        return ServiceFixtures.completionHandler(store, enqueuer, mock(DispatcherRouter.class), metrics);
    }

    @Test
    void theRecordMonitorIsFreeWhileTheNextAttemptIsPublished() throws Exception {
        ExecutionRecord executionRecord = seed("e1");
        CountDownLatch publishing = new CountDownLatch(1);
        CountDownLatch recordExercised = new CountDownLatch(1);
        AtomicBoolean monitorHeldDuringPublish = new AtomicBoolean(true);
        ExecutionCompletionHandler handler = handlerPublishingWith((task, due, rejected) -> {
            monitorHeldDuringPublish.set(Thread.holdsLock(executionRecord));
            publishing.countDown();
            try {
                recordExercised.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            return true;
        });

        Thread completion = new Thread(
                () -> handler.completeExecution("e1", InvocationResult.error("ERROR", "attempt 1 failed")));
        completion.start();

        assertThat(publishing.await(5, TimeUnit.SECONDS)).isTrue();
        // A second party takes the record while the publication is still in flight. It can only
        // get in because the completion released the monitor before publishing.
        synchronized (executionRecord) {
            assertThat(executionRecord.task().attempt()).isEqualTo(2);
            assertThat(executionRecord.state()).isEqualTo(ExecutionState.QUEUED);
        }
        recordExercised.countDown();
        completion.join(TimeUnit.SECONDS.toMillis(5));

        assertThat(completion.isAlive()).isFalse();
        assertThat(monitorHeldDuringPublish).isFalse();
        assertThat(executionRecord.completion().isDone()).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    void callbackWinsDuringPublication() throws Exception {
        var capacity = new FunctionCapacityRegistry();
        capacity.register("fn", 1);
        var task = new InvocationTask("race", "fn", SPEC, new InvocationRequest("payload", null),
                null, null, Instant.now(), 1, InvocationKind.ASYNC);
        var retryInput = new AtomicReference<InvocationTask>();
        var record = spy(ExecutionFixtures.record(task.executionId(), task, capacity));
        doAnswer(call -> {
            InvocationTask prepared = spy((InvocationTask) call.callRealMethod());
            retryInput.set(prepared);
            return prepared;
        }).when(record).prepareForQueue();
        store.put(record);
        var strategy = mock(SchedulingStrategy.class);
        when(strategy.id()).thenReturn("test");
        when(strategy.newIndex()).thenReturn(mock(SchedulingIndex.class));
        var dispatch = mock(EngineDispatch.class);
        doAnswer(call -> {
            store.removed(call.getArgument(0));
            return null;
        }).when(dispatch).removed(any());
        var prepared = new CountDownLatch(1);
        var publish = new CountDownLatch(1);
        try (var engine = new SchedulerEngine(new PendingWorkStore(10), new StrategyRegistry(List.of(strategy)),
                "test", dispatch, generation -> true, capacity.activeGeneration("fn")::equals,
                Clock.systemUTC(), System::nanoTime)) {
            store.onTerminal(settled -> engine.removeExecution(settled.executionId()));
            ObjectProvider<SchedulerEngine> engineProvider = mock(ObjectProvider.class);
            when(engineProvider.getObject()).thenAnswer(call -> {
                prepared.countDown();
                assertThat(publish.await(5, TimeUnit.SECONDS)).isTrue();
                return engine;
            });
            var enqueuer = new EngineInvocationEnqueuer(engineProvider, capacity, () -> 1L,
                    EngineInvocationEnqueuer.AdmissionProfile.FUNCTION_QUEUE, true,
                    mock(ObjectProvider.class), Clock.systemUTC(), store);
            var router = mock(DispatcherRouter.class);
            var handler = ServiceFixtures.completionHandler(store, enqueuer, router, metrics,
                    null, capacity);
            var ownership = new TestDispatchOwnership();
            var transport = ownership.dispatch(handler, router, task);
            var failure = DispatchResult.warm(InvocationResult.error("ERROR", "attempt 1 failed"));
            CompletableFuture<Void> complete = CompletableFuture.runAsync(() -> transport.complete(failure));
            var callback = InvocationResult.successWithEnvelope("callback", 202, Map.of("X-Test", "callback"), null);
            try {
                assertThat(prepared.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(record.task().attempt()).isEqualTo(2);
                handler.completeExecution(task.executionId(), callback, 2);
                assertThat(record.completion().get(5, TimeUnit.SECONDS)).isEqualTo(callback);
            } finally {
                publish.countDown();
            }
            complete.get(5, TimeUnit.SECONDS);
            engine.tick();

            assertThat(engine.snapshotQueues().pending()).isZero();
            verify(dispatch).removed(any());
            verify(dispatch, never()).submit(any());
            verify(router).dispatchExternal(any());
            assertThat(ownership.releases()).isEqualTo(1);
            verify(retryInput.get()).releaseQueuedInput();
            assertThat(record.completion().join()).isEqualTo(callback);
        }
    }

    @Test
    void publishingTheNextAttemptIsNotASecondAdmission() {
        ExecutionRecord executionRecord = seed("e2");
        ExecutionCompletionHandler handler = handlerPublishingWith((task, due, rejected) -> true);

        handler.completeExecution("e2", InvocationResult.error("ERROR", "attempt 1 failed"));

        assertThat(executionRecord.task().attempt()).isEqualTo(2);
        verify(metrics, never()).admitted(anyString(), any());
        verify(metrics).enqueue("fn");
    }

    @Test
    void aFailedPublicationConcludesTheSameExecutionWithoutRefusingAnAdmission() {
        ExecutionRecord executionRecord = seed("e3");
        ExecutionCompletionHandler handler = handlerPublishingWith((task, due, rejected) -> false);

        handler.completeExecution("e3", InvocationResult.error("ERROR", "attempt 1 failed"));

        assertThat(executionRecord.state()).isEqualTo(ExecutionState.ERROR);
        assertThat(executionRecord.completion().isDone()).isTrue();
        verify(metrics).queueRejected("fn");
        verify(metrics, never()).refused(anyString(), any());
    }
    @Test
    void lateRefusalPreservesOriginalErrorAndDoesNotReenterRetryPolicy() {
        ExecutionRecord record = seed("late");
        var refusal = new java.util.concurrent.atomic.AtomicReference<Runnable>();
        var publications = new java.util.concurrent.atomic.AtomicInteger();
        ExecutionCompletionHandler handler = handlerPublishingWith((task, due, rejected) -> {
            publications.incrementAndGet();
            refusal.set(rejected);
            assertThat(Thread.holdsLock(record)).isFalse();
            return true;
        });
        handler.completeExecution("late", InvocationResult.error("ORIGINAL", "attempt failed"));
        refusal.get().run();
        refusal.get().run();
        assertThat(record.completion().join().error().code()).isEqualTo("ORIGINAL");
        assertThat(record.task().attempt()).isEqualTo(2);
        assertThat(publications).hasValue(1);
    }

    @Test
    void refusalMayRunBeforePublicationReturnsTrue() {
        ExecutionRecord record = seed("inline");
        ExecutionCompletionHandler handler = handlerPublishingWith((task, due, rejected) -> {
            rejected.run();
            return true;
        });
        handler.completeExecution("inline", InvocationResult.error("ORIGINAL", "attempt failed"));
        assertThat(record.completion().join().error().code()).isEqualTo("ORIGINAL");
        assertThat(record.task().attempt()).isEqualTo(2);
    }

    @Test
    void throwingPublicationPreservesOriginalFailureAndRetryCount() {
        var record = seed("throw");
        var handler = handlerPublishingWith((task, due, rejected) -> {
            throw new java.util.concurrent.RejectedExecutionException("closed");
        });
        handler.completeExecution("throw", InvocationResult.error("ORIGINAL", "busy"), 1);
        assertThat(record.completion().join().error().code()).isEqualTo("ORIGINAL");
        verify(metrics).retry("fn");
        verify(metrics).error("fn");
    }

    @Test
    void configuredBackoffReachesMeteredPublication() {
        var record = seed("configured");
        var due = new java.util.concurrent.atomic.AtomicReference<Instant>();
        var before = Instant.now();
        var handler = ServiceFixtures.completionHandler(store, (task, instant, rejected) -> {
            due.set(instant);
            return true;
        }, mock(DispatcherRouter.class), metrics, null, null,
                new it.unimib.datai.nanofaas.controlplane.config.RetryProperties(
                        java.time.Duration.ofSeconds(4), java.time.Duration.ofSeconds(4)));
        handler.completeExecution("configured", InvocationResult.error("ORIGINAL", "busy"), 1);
        assertThat(due.get()).isBetween(before.plusSeconds(2), Instant.now().plusSeconds(4));
        assertThat(record.task().attempt()).isEqualTo(2);
        verify(metrics).retry("fn");
        verify(metrics).enqueue("fn");
    }

}
