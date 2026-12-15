package it.unimib.datai.nanofaas.controlplane.service;

import it.unimib.datai.nanofaas.controlplane.capacity.FunctionCapacityRegistry;
import it.unimib.datai.nanofaas.controlplane.execution.ExecutionFixtures;
import it.unimib.datai.nanofaas.common.model.ExecutionMode;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.common.model.InvocationRequest;
import it.unimib.datai.nanofaas.common.model.InvocationResult;
import it.unimib.datai.nanofaas.controlplane.dispatch.DispatchResult;
import it.unimib.datai.nanofaas.controlplane.dispatch.DispatcherRouter;
import it.unimib.datai.nanofaas.controlplane.execution.ExecutionRecord;
import it.unimib.datai.nanofaas.controlplane.execution.ExecutionState;
import it.unimib.datai.nanofaas.controlplane.execution.ExecutionStore;
import it.unimib.datai.nanofaas.executionruntimeapi.InvocationKind;
import it.unimib.datai.nanofaas.executionruntimeapi.InvocationTask;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A3: retry round trip for the profile with no queue module loaded at all - the
 * profile configured by {@link ServiceDefaultsConfiguration} serves by default.
 * Uses the real {@link ExecutorBackedInvocationEnqueuer} (not a mock/no-op) wired to a
 * real {@link ExecutionCompletionHandler}, with {@link DispatcherRouter} mocked to
 * control attempt outcomes. Retry now happens off the calling thread, so assertions
 * poll with Awaitility instead of asserting immediately after {@code dispatch}.
 */
class InvocationServiceCoreRetryTest {

    private ExecutorService retryExecutor;
    private ExecutionStore store;
    private it.unimib.datai.nanofaas.controlplane.config.RetryProperties retryProperties =
            new it.unimib.datai.nanofaas.controlplane.config.RetryProperties(null, null);
    private final java.util.List<ExecutorBackedInvocationEnqueuer> enqueuers = new java.util.ArrayList<>();
    /** The one capacity of the test: records are admitted on it and the handler dispatches on it. */
    private final it.unimib.datai.nanofaas.controlplane.capacity.FunctionCapacityRegistry capacity =
            new it.unimib.datai.nanofaas.controlplane.capacity.FunctionCapacityRegistry();

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void immediateRetryRefusalLeavesCleanupWithTheCaller(boolean throwsException) {
        store = ExecutionFixtures.store();
        AtomicReference<InvocationTask> queued = new AtomicReference<>();
        ExecutionRecord record = seedWithObservedQueueInput("exec-refused-retry", queued);
        ExecutionCompletionHandler handler = ServiceFixtures.completionHandler(store,
                (task, due, onRejected) -> {
                    if (throwsException) throw new RejectedExecutionException("retry scheduler closed");
                    return false;
                }, mock(DispatcherRouter.class), new Metrics(new SimpleMeterRegistry(), capacity));

        var originalError = InvocationResult.error("ORIGINAL", "attempt failed");
        handler.completeExecution(record.executionId(), originalError, 1);

        verify(queued.get()).releaseQueuedInput();
        assertThat(record.completion().join()).isEqualTo(originalError);
    }

    @Test
    void refusalAfterAcceptanceLeavesCleanupWithTheCallback() {
        store = ExecutionFixtures.store();
        AtomicReference<InvocationTask> queued = new AtomicReference<>();
        ExecutionRecord record = seedWithObservedQueueInput("exec-late-refusal", queued);
        AtomicReference<Runnable> lateRefusal = new AtomicReference<>();
        ExecutionCompletionHandler handler = ServiceFixtures.completionHandler(store,
                (task, due, onRejected) -> {
                    lateRefusal.set(onRejected);
                    return true;
                }, mock(DispatcherRouter.class), new Metrics(new SimpleMeterRegistry(), capacity));

        var originalError = InvocationResult.error("ORIGINAL", "attempt failed");
        handler.completeExecution(record.executionId(), originalError, 1);

        verify(queued.get(), never()).releaseQueuedInput();
        assertThat(record.completion()).isNotDone();

        lateRefusal.get().run();

        verify(queued.get()).releaseQueuedInput();
        assertThat(record.completion().join()).isEqualTo(originalError);
    }

    private ExecutionRecord seedWithObservedQueueInput(String executionId, AtomicReference<InvocationTask> queued) {
        capacity.register("fn", 4);
        InvocationTask first = task(executionId, spec(1));
        ExecutionRecord record = spy(ExecutionFixtures.record(executionId, first, capacity));
        doAnswer(call -> {
            InvocationTask prepared = spy((InvocationTask) call.callRealMethod());
            queued.set(prepared);
            return prepared;
        }).when(record).prepareForQueue();
        store.put(record);
        return record;
    }

    @AfterEach
    void tearDown() {
        enqueuers.forEach(ExecutorBackedInvocationEnqueuer::shutdown);
        if (retryExecutor != null) {
            retryExecutor.shutdownNow();
        }
    }

    /**
     * ExecutionCompletionHandler and ExecutorBackedInvocationEnqueuer are mutually
     * referential in production (via an ObjectProvider, see ServiceDefaultsConfiguration);
     * in a plain unit test there is no Spring container to worry about circular eager
     * creation for, so the handler reference is simply patched in right after construction.
     */
    private ExecutionCompletionHandler newHandlerWithRealRetryEnqueuer(DispatcherRouter dispatcherRouter) {
        store = ExecutionFixtures.store();
        retryExecutor = new it.unimib.datai.nanofaas.controlplane.scheduler.BoundedSchedulerExecutors()
                .newBoundedExecutor("test-core-retry", 2, 4, 32);
        return handlerBackedBy(store, dispatcherRouter, retryExecutor);
    }

    private ExecutionCompletionHandler handlerBackedBy(ExecutionStore store,
                                                               DispatcherRouter dispatcherRouter,
                                                               ExecutorService executor) {
        ExecutionCompletionHandler[] handlerHolder = new ExecutionCompletionHandler[1];
        capacity.register("fn", 4);
        var timer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
        ExecutorBackedInvocationEnqueuer enqueuer =
                new ExecutorBackedInvocationEnqueuer(t -> handlerHolder[0].dispatch(t), capacity, executor, timer, 264, java.time.Clock.systemUTC(), store); // NOSONAR (java:S1612): handlerHolder[0]::dispatch would capture null
        ExecutionCompletionHandler handler =
                ServiceFixtures.completionHandler(store, enqueuer, dispatcherRouter, new Metrics(new SimpleMeterRegistry(), new FunctionCapacityRegistry()),
                        null, capacity, retryProperties);
        enqueuers.add(enqueuer);
        handlerHolder[0] = handler;
        return handler;
    }

    private static FunctionSpec spec(int maxRetries) {
        return new FunctionSpec("fn", "test-image", null, null, null,
                30_000, 4, 100, maxRetries, null, ExecutionMode.EXTERNAL, null, null, null);
    }

    private static InvocationTask task(String executionId, FunctionSpec spec) {
        return new InvocationTask(executionId, spec.name(), spec, new InvocationRequest("payload", null),
                null, null, Instant.now(), 1, InvocationKind.ASYNC);
    }

    private ExecutionRecord seedRecord(FunctionSpec spec, String executionId) {
        InvocationTask task = task(executionId, spec);
        ExecutionRecord executionRecord = ExecutionFixtures.record(task.executionId(), task, capacity);
        store.put(executionRecord);
        return executionRecord;
    }

    /** A dispatcher whose dispatchLocal fails {@code failuresBeforeSuccess} times, then succeeds. */
    private static DispatcherRouter dispatcherFailingThenSucceeding(int failuresBeforeSuccess, AtomicInteger attempts) {
        DispatcherRouter router = mock(DispatcherRouter.class);
        when(router.dispatchExternal(any())).thenAnswer(invocation -> {
            int attempt = attempts.incrementAndGet();
            if (attempt <= failuresBeforeSuccess) {
                return CompletableFuture.completedFuture(
                        DispatchResult.warm(InvocationResult.error("ERROR", "attempt " + attempt + " failed")));
            }
            return CompletableFuture.completedFuture(DispatchResult.warm(InvocationResult.success("ok")));
        });
        return router;
    }

    private static DispatcherRouter alwaysFailingDispatcher(AtomicInteger attempts) {
        DispatcherRouter router = mock(DispatcherRouter.class);
        when(router.dispatchExternal(any())).thenAnswer(invocation -> {
            attempts.incrementAndGet();
            return CompletableFuture.completedFuture(
                    DispatchResult.warm(InvocationResult.error("ERROR", "always fails")));
        });
        return router;
    }

    @Test
    void zeroRetries_immediateSuccess_singleAttempt() {
        AtomicInteger attempts = new AtomicInteger();
        ExecutionCompletionHandler handler = newHandlerWithRealRetryEnqueuer(dispatcherFailingThenSucceeding(0, attempts));
        FunctionSpec spec = spec(0);
        ExecutionRecord executionRecord = seedRecord(spec, "exec-0-retry-success");

        handler.dispatchDirect(executionRecord.task());

        await().atMost(2, TimeUnit.SECONDS).untilAsserted(() -> assertThat(executionRecord.completion().isDone()).isTrue());
        assertThat(executionRecord.completion().join().success()).isTrue();
        assertThat(executionRecord.state()).isEqualTo(ExecutionState.SUCCESS);
        assertThat(attempts.get()).isEqualTo(1);
    }

    @Test
    void zeroRetries_definitiveFailure_singleAttempt() {
        AtomicInteger attempts = new AtomicInteger();
        ExecutionCompletionHandler handler = newHandlerWithRealRetryEnqueuer(alwaysFailingDispatcher(attempts));
        FunctionSpec spec = spec(0);
        ExecutionRecord executionRecord = seedRecord(spec, "exec-0-retry-failure");

        handler.dispatchDirect(executionRecord.task());

        await().atMost(2, TimeUnit.SECONDS).untilAsserted(() -> assertThat(executionRecord.completion().isDone()).isTrue());
        assertThat(executionRecord.completion().join().success()).isFalse();
        assertThat(executionRecord.state()).isEqualTo(ExecutionState.ERROR);
        assertThat(attempts.get()).isEqualTo(1);
    }

    @Test
    void oneRetry_errorThenSuccess() {
        AtomicInteger attempts = new AtomicInteger();
        ExecutionCompletionHandler handler = newHandlerWithRealRetryEnqueuer(dispatcherFailingThenSucceeding(1, attempts));
        FunctionSpec spec = spec(1);
        ExecutionRecord executionRecord = seedRecord(spec, "exec-1-retry-success");

        handler.dispatchDirect(executionRecord.task());

        await().atMost(2, TimeUnit.SECONDS).untilAsserted(() -> assertThat(executionRecord.completion().isDone()).isTrue());
        assertThat(executionRecord.completion().join().success()).isTrue();
        assertThat(executionRecord.state()).isEqualTo(ExecutionState.SUCCESS);
        assertThat(attempts.get()).isEqualTo(2); // 1 initial + 1 retry
    }

    @Test
    void oneRetry_definitiveFailureAfterExhaustion() {
        AtomicInteger attempts = new AtomicInteger();
        ExecutionCompletionHandler handler = newHandlerWithRealRetryEnqueuer(alwaysFailingDispatcher(attempts));
        FunctionSpec spec = spec(1);
        ExecutionRecord executionRecord = seedRecord(spec, "exec-1-retry-failure");

        handler.dispatchDirect(executionRecord.task());

        await().atMost(2, TimeUnit.SECONDS).untilAsserted(() -> assertThat(executionRecord.completion().isDone()).isTrue());
        assertThat(executionRecord.completion().join().success()).isFalse();
        assertThat(executionRecord.state()).isEqualTo(ExecutionState.ERROR);
        assertThat(attempts.get()).isEqualTo(2); // 1 initial + 1 retry, then exhausted
    }

    @Test
    void threeRetries_errorThenSuccess_atMostFourAttempts() {
        AtomicInteger attempts = new AtomicInteger();
        ExecutionCompletionHandler handler = newHandlerWithRealRetryEnqueuer(dispatcherFailingThenSucceeding(3, attempts));
        FunctionSpec spec = spec(3);
        ExecutionRecord executionRecord = seedRecord(spec, "exec-3-retry-success");

        handler.dispatchDirect(executionRecord.task());

        await().atMost(2, TimeUnit.SECONDS).untilAsserted(() -> assertThat(executionRecord.completion().isDone()).isTrue());
        assertThat(executionRecord.completion().join().success()).isTrue();
        assertThat(executionRecord.state()).isEqualTo(ExecutionState.SUCCESS);
        assertThat(attempts.get()).isEqualTo(4); // 1 initial + 3 retries
    }

    @Test
    void threeRetries_definitiveFailure_neverExceedsFourAttempts() {
        AtomicInteger attempts = new AtomicInteger();
        ExecutionCompletionHandler handler = newHandlerWithRealRetryEnqueuer(alwaysFailingDispatcher(attempts));
        FunctionSpec spec = spec(3);
        ExecutionRecord executionRecord = seedRecord(spec, "exec-3-retry-failure");

        handler.dispatchDirect(executionRecord.task());

        await().atMost(2, TimeUnit.SECONDS).untilAsserted(() -> assertThat(executionRecord.completion().isDone()).isTrue());
        assertThat(executionRecord.completion().join().success()).isFalse();
        assertThat(executionRecord.state()).isEqualTo(ExecutionState.ERROR);
        // Give any wrongly-scheduled extra attempt a chance to show up before asserting the bound.
        await().pollDelay(200, TimeUnit.MILLISECONDS).atMost(1, TimeUnit.SECONDS)
                .untilAsserted(() -> assertThat(attempts.get()).isEqualTo(4)); // 1 initial + 3 retries, never more
    }

    @Test
    void executorShutdown_terminatesTheRequestWithoutOrphanedQueuedState() {
        AtomicInteger attempts = new AtomicInteger();
        ExecutionCompletionHandler handler = newHandlerWithRealRetryEnqueuer(alwaysFailingDispatcher(attempts));
        FunctionSpec spec = spec(3);
        ExecutionRecord executionRecord = seedRecord(spec, "exec-executor-shutdown");

        retryExecutor.shutdown(); // simulate the pool being unavailable before the first failure

        handler.dispatchDirect(executionRecord.task());

        await().atMost(2, TimeUnit.SECONDS).untilAsserted(() -> assertThat(executionRecord.completion().isDone()).isTrue());
        assertThat(executionRecord.completion().join().success()).isFalse();
        assertThat(executionRecord.state()).isNotEqualTo(ExecutionState.QUEUED);
        assertThat(executionRecord.state()).isEqualTo(ExecutionState.ERROR);
        assertThat(attempts.get()).isEqualTo(1); // only the initial attempt ran; the retry never got scheduled
    }

    @Test
    void poolSaturation_terminatesTheRequestWithoutOrphanedQueuedState() throws InterruptedException {
        store = ExecutionFixtures.store();
        // core=1, max=1, queue capacity=1: pin the worker and fill the queue before the
        // execution's own retry attempt is scheduled, forcing enqueue() to reject it.
        retryExecutor = new it.unimib.datai.nanofaas.controlplane.scheduler.BoundedSchedulerExecutors()
                .newBoundedExecutor("test-core-retry-saturated", 1, 1, 1);
        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        retryExecutor.execute(() -> {
            workerStarted.countDown();
            try {
                releaseWorker.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        });
        assertThat(workerStarted.await(2, TimeUnit.SECONDS)).isTrue();
        retryExecutor.execute(() -> { }); // occupies the single queue slot

        AtomicInteger attempts = new AtomicInteger();
        DispatcherRouter router = alwaysFailingDispatcher(attempts);
        ExecutionCompletionHandler handler = handlerBackedBy(store, router, retryExecutor);

        FunctionSpec spec = spec(3);
        ExecutionRecord executionRecord = seedRecord(spec, "exec-pool-saturated");

        handler.dispatchDirect(executionRecord.task());

        await().atMost(2, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(executionRecord.completion().isDone()).isTrue());
        assertThat(executionRecord.completion().join().success()).isFalse();
        assertThat(executionRecord.state()).isNotEqualTo(ExecutionState.QUEUED);
        assertThat(executionRecord.state()).isEqualTo(ExecutionState.ERROR);
        assertThat(attempts.get()).isEqualTo(1);

        releaseWorker.countDown();
    }

    @Test
    void manyImmediateRetries_doNotOverflowTheStack() {
        // Regression for "avoid recursion when the future completes immediately": echo-style
        // dispatch resolves synchronously, so without the executor hop, handleRetry -> enqueue
        // -> dispatch -> handleRetry would recurse directly on the calling thread.
        // Keep the stack-safety workload fast while still using the real timer and worker hops.
        retryProperties = new it.unimib.datai.nanofaas.controlplane.config.RetryProperties(
                java.time.Duration.ofNanos(1), java.time.Duration.ofNanos(1));
        int maxRetries = 20_000;
        AtomicInteger attempts = new AtomicInteger();
        ExecutionCompletionHandler handler = newHandlerWithRealRetryEnqueuer(alwaysFailingDispatcher(attempts));
        FunctionSpec spec = spec(maxRetries);
        ExecutionRecord executionRecord = seedRecord(spec, "exec-many-retries");

        handler.dispatchDirect(executionRecord.task());

        await().atMost(30, TimeUnit.SECONDS).untilAsserted(() -> assertThat(executionRecord.completion().isDone()).isTrue());
        assertThat(executionRecord.state()).isEqualTo(ExecutionState.ERROR);
        assertThat(attempts.get()).isEqualTo(maxRetries + 1);
    }
}
