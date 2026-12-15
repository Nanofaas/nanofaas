package it.unimib.datai.nanofaas.controlplane.service;

import it.unimib.datai.nanofaas.executionruntimeapi.RetryScheduler;
import it.unimib.datai.nanofaas.controlplane.execution.OverridableExecutionRecord;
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
import it.unimib.datai.nanofaas.controlplane.execution.IdempotencyStore;
import it.unimib.datai.nanofaas.executionruntimeapi.InvocationKind;
import it.unimib.datai.nanofaas.executionruntimeapi.InvocationTask;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ExecutionCompletionHandlerTest {
    private final TestDispatchOwnership ownership = new TestDispatchOwnership();

    @Mock private RetryScheduler enqueuer;
    @Mock private Metrics metrics;
    @Mock private DispatcherRouter dispatcherRouter;
    @Mock private DeploymentWakeUpGate wakeUpGate;

    private ExecutionStore executionStore;
    private ExecutionCompletionHandler completionHandler;

    private FunctionSpec testSpec;

    @BeforeEach
    void setUp() {
        executionStore = ExecutionFixtures.store();
        completionHandler = ServiceFixtures.completionHandler(executionStore, enqueuer, dispatcherRouter, metrics, wakeUpGate);

        testSpec = new FunctionSpec(
                "testFunc", "test-image", null, null, null,
                30000, 4, 100, 3, null, ExecutionMode.EXTERNAL, null, null, null
        );

        io.micrometer.core.instrument.simple.SimpleMeterRegistry meterRegistry =
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        var latency = io.micrometer.core.instrument.Timer.builder("test-latency").register(meterRegistry);
        var queueWait = io.micrometer.core.instrument.Timer.builder("test-queue-wait").register(meterRegistry);
        var e2eLatency = io.micrometer.core.instrument.Timer.builder("test-e2e").register(meterRegistry);
        var initDuration = io.micrometer.core.instrument.Timer.builder("test-init").register(meterRegistry);
        when(metrics.latency(anyString())).thenReturn(latency);
        when(metrics.queueWait(anyString())).thenReturn(queueWait);
        when(metrics.e2eLatency(anyString())).thenReturn(e2eLatency);
        when(metrics.initDuration(anyString())).thenReturn(initDuration);
        when(metrics.timers(anyString())).thenReturn(
                new Metrics.FunctionTimers(latency, initDuration, queueWait, e2eLatency));
    }

    // ─── dispatch tests ────────────────────────────────────────────────────────

    @Test
    void terminalRecordsTheOriginalPathAndTerminalResult() {
        InvocationTask task = task("terminal-observation", "testFunc", ExecutionMode.EXTERNAL);
        InvocationResult result = InvocationResult.success("ok");
        completionHandler.terminal(task, result, 80_000_000L);
        verify(metrics).completion("testFunc", task.kind(), result, 80_000_000L);
    }

    @Test
    void dispatch_whenExecutionRecordMissing_releasesSlotAndSkipsRouter() {
        InvocationTask missingTask = new InvocationTask(
                "missing-exec", "fn",
                functionSpec("fn", ExecutionMode.EXTERNAL),
                new InvocationRequest("payload", Map.of()),
                null, null, Instant.now(), 1
        ,
        InvocationKind.SYNC
    );

        completionHandler.dispatch(ownership.acquire(missingTask));

        assertThat(ownership.releases("fn")).isEqualTo(1);
        verifyNoInteractions(dispatcherRouter);
    }

    @Test
    void dispatch_whenExecutionAlreadyTerminal_releasesSlotAndSkipsRouter() {
        InvocationTask task = task("exec-timeout-before-dispatch", "local-fn", ExecutionMode.EXTERNAL);
        ExecutionRecord executionRecord = ExecutionFixtures.record(task.executionId(), task);
        executionStore.put(executionRecord);
        ExecutionFixtures.timeOut(executionRecord);

        completionHandler.dispatch(ownership.acquire(task));

        assertThat(ownership.releases("local-fn")).isEqualTo(1);
        verifyNoInteractions(dispatcherRouter);
        assertThat(executionRecord.state()).isEqualTo(ExecutionState.TIMEOUT);
    }

    @Test
    void dispatch_whenRouterThrowsSynchronously_completesExecutionWithError() throws Exception {
        InvocationTask task = task("exec-1", "local-fn", ExecutionMode.EXTERNAL);
        ExecutionRecord executionRecord = ExecutionFixtures.record(task.executionId(), task);
        executionStore.put(executionRecord);

        when(dispatcherRouter.dispatchExternal(any())).thenThrow(new RuntimeException("router down"));

        assertThatCode(() -> completionHandler.dispatch(ownership.acquire(task))).doesNotThrowAnyException();

        InvocationResult result = executionRecord.completion().get(1, TimeUnit.SECONDS);
        assertThat(result.success()).isFalse();
        assertThat(result.error().code()).isEqualTo("EXTERNAL_ERROR");
        assertThat(result.error().message()).contains("router down");
        assertThat(executionRecord.state()).isEqualTo(ExecutionState.ERROR);
        assertThat(ownership.releases("local-fn")).isEqualTo(1);
    }

    @Test
    void dispatch_poolMode_routesToPoolDispatcherAndCompletesSuccess() throws Exception {
        InvocationTask task = task("exec-2", "pool-fn", ExecutionMode.EXTERNAL);
        ExecutionRecord executionRecord = ExecutionFixtures.record(task.executionId(), task);
        executionStore.put(executionRecord);

        when(dispatcherRouter.dispatchExternal(any())).thenReturn(
                CompletableFuture.completedFuture(DispatchResult.warm(InvocationResult.success("ok"))));

        completionHandler.dispatch(ownership.acquire(task));

        InvocationResult result = executionRecord.completion().get(1, TimeUnit.SECONDS);
        assertThat(result.success()).isTrue();
        assertThat(result.output()).isEqualTo("ok");
        assertThat(executionRecord.state()).isEqualTo(ExecutionState.SUCCESS);
        verify(dispatcherRouter).dispatchExternal(ownership.acquire(task));
        verifyNoInteractions(wakeUpGate);
    }

    @Test
    void dispatch_deploymentWaitsForWakeUpBeforeRoutingExternally() throws Exception {
        InvocationTask task = task("exec-deployment", "deployment-fn", ExecutionMode.DEPLOYMENT);
        ExecutionRecord executionRecord = ExecutionFixtures.record(task.executionId(), task);
        executionStore.put(executionRecord);
        CompletableFuture<Void> wakeUp = new CompletableFuture<>();
        when(wakeUpGate.ensureReady(ownership.acquire(task))).thenReturn(wakeUp);
        when(dispatcherRouter.dispatchExternal(ownership.acquire(task))).thenReturn(
                CompletableFuture.completedFuture(DispatchResult.warm(InvocationResult.success("ok"))));

        completionHandler.dispatch(ownership.acquire(task));

        verify(wakeUpGate).ensureReady(ownership.acquire(task));
        verify(dispatcherRouter, never()).dispatchExternal(ownership.acquire(task));
        wakeUp.complete(null);

        assertThat(executionRecord.completion().get(1, TimeUnit.SECONDS).success()).isTrue();
        verify(dispatcherRouter).dispatchExternal(ownership.acquire(task));
    }

    @Test
    void dispatch_deploymentWakeUpFailureCompletesWithDistinctErrorWithoutRouting() throws Exception {
        FunctionSpec deploymentSpec = functionSpec("deployment-fn", ExecutionMode.DEPLOYMENT, 0);
        InvocationTask task = new InvocationTask(
                "exec-deployment-failure", "deployment-fn", deploymentSpec,
                new InvocationRequest("payload", Map.of()), null, null, Instant.now(), 1,
                InvocationKind.SYNC
            );
        ExecutionRecord executionRecord = ExecutionFixtures.record(task.executionId(), task);
        executionStore.put(executionRecord);
        CompletableFuture<Void> failedWakeUp = new CompletableFuture<>();
        failedWakeUp.completeExceptionally(new IllegalStateException("DEPLOYMENT_WAKE_UP_TIMEOUT"));
        when(wakeUpGate.ensureReady(ownership.acquire(task))).thenReturn(failedWakeUp);

        completionHandler.dispatch(ownership.acquire(task));

        InvocationResult result = executionRecord.completion().get(1, TimeUnit.SECONDS);
        assertThat(result.success()).isFalse();
        assertThat(result.error().code()).isEqualTo("DEPLOYMENT_WAKE_UP_FAILED");
        assertThat(result.error().message()).contains("DEPLOYMENT_WAKE_UP_TIMEOUT");
        verify(dispatcherRouter, never()).dispatchExternal(ownership.acquire(task));
    }

    // ─── completeExecution / retry tests ──────────────────────────────────────

    @Test
    void completeExecution_withRetry_doesNotCompleteTheFuture() {
        ExecutionRecord executionRecord = recordInStore("exec-retry", testSpec, "idem-key");
        when(enqueuer.enqueue(any(), any(), any())).thenReturn(true);

        completionHandler.completeExecution("exec-retry", InvocationResult.error("ERROR", "First attempt failed"));

        assertThat(executionRecord.completion().isDone()).isFalse();
        assertThat(executionRecord.state()).isEqualTo(ExecutionState.QUEUED);
        assertThat(executionRecord.task().attempt()).isEqualTo(2);
        verify(enqueuer, times(1)).enqueue(any(), any(), any());
    }

    @Test
    void completeExecution_afterMaxRetries_completesTheFuture() {
        ExecutionRecord executionRecord = recordInStore("exec-max", testSpec, null);
        when(enqueuer.enqueue(any(), any(), any())).thenReturn(true);

        // Attempt 1
        completionHandler.completeExecution("exec-max", InvocationResult.error("ERROR", "Attempt 1 failed"));
        assertThat(executionRecord.completion().isDone()).isFalse();
        assertThat(executionRecord.task().attempt()).isEqualTo(2);

        // Attempt 2
        executionRecord.markRunning();
        completionHandler.completeExecution("exec-max", InvocationResult.error("ERROR", "Attempt 2 failed"));
        assertThat(executionRecord.completion().isDone()).isFalse();
        assertThat(executionRecord.task().attempt()).isEqualTo(3);

        // Attempt 3
        executionRecord.markRunning();
        completionHandler.completeExecution("exec-max", InvocationResult.error("ERROR", "Attempt 3 failed"));
        assertThat(executionRecord.completion().isDone()).isFalse();
        assertThat(executionRecord.task().attempt()).isEqualTo(4);

        // Attempt 4 (initial attempt + maxRetries=3)
        executionRecord.markRunning();
        completionHandler.completeExecution("exec-max", InvocationResult.error("ERROR", "Attempt 4 failed"));

        assertThat(executionRecord.completion().isDone()).isTrue();
        assertThat(executionRecord.state()).isEqualTo(ExecutionState.ERROR);
    }

    @Test
    void completeExecution_withSuccess_completesImmediately() {
        ExecutionRecord executionRecord = recordInStore("exec-ok", testSpec, null);

        completionHandler.completeExecution("exec-ok", InvocationResult.success("result"));

        assertThat(executionRecord.completion().isDone()).isTrue();
        assertThat(executionRecord.state()).isEqualTo(ExecutionState.SUCCESS);
        assertThat(executionRecord.snapshot().output()).isEqualTo("result");
    }

    @Test
    void completeExecution_withSuccess_readsFieldsUnderLockWithoutSnapshot() {
        CountingExecutionRecord executionRecord = countingRecordInStore("exec-count", testSpec);

        completionHandler.completeExecution("exec-count", InvocationResult.success("result"));

        assertThat(executionRecord.snapshotReads()).isZero();
        // Two readers, one each: the completion path computing the durations, and the store's
        // terminal listener checking whether this record has a conclusion left to record.
        assertThat(executionRecord.finishedAtNanosReads()).isEqualTo(2);
    }

    @Test
    void completeExecution_afterTimeout_doesNotOverwriteTimeoutOrEmitSuccessMetrics() {
        ExecutionRecord executionRecord = recordInStore("exec-timeout", testSpec, null);
        executionRecord.markRunning();
        ExecutionFixtures.timeOut(executionRecord);

        completionHandler.completeExecution("exec-timeout", InvocationResult.success("late-result"));

        assertThat(executionRecord.state()).isEqualTo(ExecutionState.TIMEOUT);
        assertThat(executionRecord.snapshot().output()).isNull();
        verify(metrics, never()).success("testFunc");
        verify(metrics, never()).error("testFunc");
    }

    @Test
    void retry_preservesExecutionId() {
        ExecutionRecord executionRecord = recordInStore("exec-preserve", testSpec, null);
        when(enqueuer.enqueue(any(), any(), any())).thenReturn(true);

        completionHandler.completeExecution("exec-preserve", InvocationResult.error("ERROR", "Failed"));

        assertThat(executionRecord.executionId()).isEqualTo("exec-preserve");
        assertThat(executionRecord.task().executionId()).isEqualTo("exec-preserve");
    }

    @Test
    void retry_clearsIdempotencyKey() {
        InvocationTask taskWithKey = new InvocationTask(
                "exec-idem", "testFunc", testSpec,
                new InvocationRequest("payload", null),
                "my-idempotency-key", null, Instant.now(), 1
        ,
        InvocationKind.SYNC
    );
        ExecutionRecord executionRecord = ExecutionFixtures.record("exec-idem", taskWithKey);
        executionStore.put(executionRecord);
        when(enqueuer.enqueue(any(), any(), any())).thenReturn(true);

        assertThat(executionRecord.task().idempotencyKey()).isEqualTo("my-idempotency-key");

        completionHandler.completeExecution("exec-idem", InvocationResult.error("ERROR", "Failed"));

        assertThat(executionRecord.task().idempotencyKey()).isNull();
    }

    // ─── queue-full retry tests ────────────────────────────────────────────────

    /** #293: a retry whose input cannot be retained concludes with the failed attempt's error. */
    @Test
    void retryWhoseInputCannotBeRetainedCompletesWithTheAttemptError() {
        when(enqueuer.enqueue(any(), any(), any())).thenReturn(true);
        var generations = new it.unimib.datai.nanofaas.controlplane.capacity.FunctionCapacityRegistry();
        generations.register(testSpec.name(), 1);
        // One reference: the canonical owner holds it, so the retry's queue owner is refused.
        var capacity = new it.unimib.datai.nanofaas.controlplane.capacity.InvocationCapacity(
                generations, Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE, 1);
        var admission = capacity.reserve(testSpec.name(), 7);
        admission.publish();
        InvocationTask task = new InvocationTask("exec-noretain", testSpec.name(), testSpec,
                new InvocationRequest("payload", null), null, null, Instant.now(), 1, InvocationKind.SYNC);
        ExecutionRecord executionRecord = ExecutionRecord.withInputResources("exec-noretain", task, admission);
        executionStore.put(executionRecord);
        executionRecord.markRunning();

        assertThatCode(() -> completionHandler.completeExecution("exec-noretain",
                InvocationResult.error("ERROR", "First attempt failed"))).doesNotThrowAnyException();

        assertThat(executionRecord.completion().isDone()).isTrue();
        assertThat(executionRecord.state()).isEqualTo(ExecutionState.ERROR);
        assertThat(executionRecord.completion().join().error().code()).isEqualTo("ERROR");
        verify(enqueuer, never()).enqueue(any(), any(), any());
        assertThat(capacity.executionReservedGlobally()).isZero();
        assertThat(capacity.inputReservedGlobally()).isZero();
    }

    /** #295: an implausible init duration is not recorded, so the timer sum cannot wrap negative. */
    @Test
    void anImplausibleInitDurationIsNotRecorded() {
        InvocationTask task = task("exec-init", "testFunc", ExecutionMode.EXTERNAL);
        var init = metrics.timers("testFunc").initDuration();

        completionHandler.completed(task, new DispatchResult(InvocationResult.success("ok"), true, Long.MAX_VALUE), 0, 1_000);
        completionHandler.completed(task, new DispatchResult(InvocationResult.success("ok"), true, -5L), 0, 1_000);
        completionHandler.completed(task, new DispatchResult(InvocationResult.success("ok"), true, 250L), 0, 1_000);

        assertThat(init.count()).isEqualTo(1);
        assertThat(init.totalTime(TimeUnit.MILLISECONDS)).isEqualTo(250.0);
    }

    @Test
    void retryWithQueueFull_completesFutureWithError() {
        when(enqueuer.enqueue(any(), any(), any())).thenReturn(false);
        ExecutionRecord executionRecord = recordInStore("exec-qfull", testSpec, null);

        completionHandler.completeExecution("exec-qfull", InvocationResult.error("ERROR", "First attempt failed"));

        assertThat(executionRecord.completion().isDone()).isTrue();
        assertThat(executionRecord.state()).isEqualTo(ExecutionState.ERROR);
        InvocationResult result = executionRecord.completion().join();
        assertThat(result.success()).isFalse();
        assertThat(result.error().code()).isEqualTo("ERROR");
    }

    @Test
    void retryWithQueueFull_afterSuccessfulRetries_completesFuture() {
        when(enqueuer.enqueue(any(), any(), any()))
                .thenReturn(true)   // first retry succeeds
                .thenReturn(false); // second retry queue full
        ExecutionRecord executionRecord = recordInStore("exec-mixed", testSpec, null);

        // First failure → retry (attempt 2)
        completionHandler.completeExecution("exec-mixed", InvocationResult.error("ERROR", "Attempt 1"));
        assertThat(executionRecord.completion().isDone()).isFalse();
        assertThat(executionRecord.task().attempt()).isEqualTo(2);

        // Second failure → retry attempt but queue full
        executionRecord.markRunning();
        completionHandler.completeExecution("exec-mixed", InvocationResult.error("ERROR", "Attempt 2"));

        assertThat(executionRecord.completion().isDone()).isTrue();
        assertThat(executionRecord.state()).isEqualTo(ExecutionState.ERROR);
    }

    // ─── helpers ──────────────────────────────────────────────────────────────

    private ExecutionRecord recordInStore(String executionId, FunctionSpec spec, String idempotencyKey) {
        InvocationTask task = new InvocationTask(
                executionId, spec.name(), spec,
                new InvocationRequest("payload", null),
                idempotencyKey, null, Instant.now(), 1
        ,
        InvocationKind.SYNC
    );
        ExecutionRecord executionRecord = ExecutionFixtures.record(executionId, task);
        executionStore.put(executionRecord);
        // RUNNING, as a dispatch leaves it. Its slot would belong to the transport, which releases
        // it once it drains (invariant I4): these tests drive completion without one.
        executionRecord.markRunning();
        return executionRecord;
    }

    private InvocationTask task(String executionId, String functionName, ExecutionMode mode) {
        return new InvocationTask(
                executionId, functionName, functionSpec(functionName, mode),
                new InvocationRequest("payload", Map.of()),
                null, null, Instant.now(), 1
        ,
        InvocationKind.SYNC
    );
    }

    private FunctionSpec functionSpec(String functionName, ExecutionMode mode) {
        return functionSpec(functionName, mode, 1);
    }

    private FunctionSpec functionSpec(String functionName, ExecutionMode mode, int maxRetries) {
        return new FunctionSpec(
                functionName, "image", null, Map.of(), null,
                1000, 1, 10, maxRetries, null, mode, null, null, null
        );
    }

    private CountingExecutionRecord countingRecordInStore(String executionId, FunctionSpec spec) {
        InvocationTask task = new InvocationTask(
                executionId, spec.name(), spec,
                new InvocationRequest("payload", null),
                null, null, Instant.now(), 1
        ,
        InvocationKind.SYNC
    );
        CountingExecutionRecord executionRecord = new CountingExecutionRecord(executionId, task);
        executionStore.put(executionRecord);
        return executionRecord;
    }

    private static final class CountingExecutionRecord extends OverridableExecutionRecord {
        private final AtomicInteger snapshotReads = new AtomicInteger();
        private final AtomicInteger finishedAtNanosReads = new AtomicInteger();

        private CountingExecutionRecord(String executionId, InvocationTask task) {
            super(executionId, task);
        }

        @Override
        public synchronized Snapshot snapshot() {
            snapshotReads.incrementAndGet();
            return super.snapshot();
        }

        @Override
        public synchronized Long finishedAtNanos() {
            finishedAtNanosReads.incrementAndGet();
            return super.finishedAtNanos();
        }

        int snapshotReads() {
            return snapshotReads.get();
        }

        int finishedAtNanosReads() {
            return finishedAtNanosReads.get();
        }
    }

    @Test
    void directCompletionDoesNotReleaseAnotherDispatchLease() {
        var capacity = new it.unimib.datai.nanofaas.controlplane.capacity.FunctionCapacityRegistry();
        capacity.register("testFunc", 1);
        var held = capacity.tryAcquireLease("testFunc", 1);
        assertThat(held).isNotNull();
        try {
            var task = new InvocationTask("direct-unowned", "testFunc", testSpec,
                    new InvocationRequest("payload", Map.of()), null, null, Instant.now(), 1,
                    InvocationKind.SYNC);
            var executionRecord = ExecutionFixtures.record(task.executionId(), task);
            executionStore.put(executionRecord);
            completionHandler.completeExecution(task.executionId(),
                    DispatchResult.warm(InvocationResult.success("ok")));
            assertThat(executionRecord.completion().join().success()).isTrue();
            assertThat(capacity.inFlight("testFunc")).isEqualTo(1);
        } finally {
            held.release();
        }
    }
}
