package it.unimib.datai.nanofaas.controlplane.service;

import it.unimib.datai.nanofaas.executionruntimeapi.RetryScheduler;
import it.unimib.datai.nanofaas.controlplane.capacity.FunctionCapacityRegistry;
import it.unimib.datai.nanofaas.controlplane.execution.ExecutionFixtures;
import it.unimib.datai.nanofaas.common.model.ExecutionMode;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.common.model.InvocationRequest;
import it.unimib.datai.nanofaas.common.model.InvocationResult;
import it.unimib.datai.nanofaas.common.model.RuntimeMode;
import it.unimib.datai.nanofaas.controlplane.dispatch.DispatcherRouter;
import it.unimib.datai.nanofaas.controlplane.execution.ExecutionRecord;
import it.unimib.datai.nanofaas.controlplane.execution.ExecutionStore;
import it.unimib.datai.nanofaas.controlplaneapi.routing.RemoteInvocationException;
import it.unimib.datai.nanofaas.controlplaneapi.routing.InvocationRouter;
import it.unimib.datai.nanofaas.executionruntimeapi.InvocationKind;
import it.unimib.datai.nanofaas.executionruntimeapi.InvocationTask;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ExecutionCompletionHandlerOffloadTest {

    private final ExecutionStore executionStore = ExecutionFixtures.store();
    private final RetryScheduler enqueuer = mock(RetryScheduler.class);
    private final DispatcherRouter dispatcherRouter = mock(DispatcherRouter.class);
    private final ExecutionCompletionHandler handler = ServiceFixtures.completionHandler(
            executionStore, enqueuer, dispatcherRouter, new Metrics(new SimpleMeterRegistry(), new FunctionCapacityRegistry()));

    private ExecutionRecord executionRecord(String executionId, String functionName) {
        FunctionSpec spec = new FunctionSpec(functionName, "img", List.of(), Map.of(), null,
                1000, 1, 10, 3, null, ExecutionMode.EXTERNAL, RuntimeMode.HTTP, null, null, null);
        InvocationTask task = new InvocationTask(executionId, functionName, spec,
                new InvocationRequest("p", Map.of()), null, null, Instant.now(), 1,
                InvocationKind.SYNC
            );
        ExecutionRecord executionRecord = ExecutionFixtures.record(executionId, task);
        executionStore.put(executionRecord);
        return executionRecord;
    }

    @Test
    void offloadedSuccessCompletesWithoutRetry() {
        // Offload never acquires local capacity, and a record holds none: there is no slot to release.
        ExecutionRecord executionRecord = executionRecord("exec-ok", "fn");

        InvocationResult result = InvocationResult.success("remote-out");
        handler.completeOffloadedExecution("exec-ok", result);

        verify(enqueuer, never()).enqueue(any(), any(), any());
        assertThat(executionRecord.completion()).isCompletedWithValue(result);
    }

    @Test
    void offloadedFunctionErrorCompletesWithoutRetry() {
        ExecutionRecord executionRecord = executionRecord("exec-err", "fn");

        InvocationResult remoteError = InvocationResult.error("BOOM", "remote function failed");
        handler.completeOffloadedExecution("exec-err", remoteError);

        verify(enqueuer, never()).enqueue(any(), any(), any());
        verify(dispatcherRouter, never()).dispatchExternal(any());
        assertThat(executionRecord.completion()).isCompletedWithValue(remoteError);
    }

    @Test
    void offloadInfraFailureCompletesExceptionallyWithoutRetry() {
        ExecutionRecord executionRecord = executionRecord("exec-fail", "fn");

        RemoteInvocationException failure = new RemoteInvocationException("http://cloud:8080", false, "unreachable");
        handler.failOffloadedExecution("exec-fail", failure);

        verify(enqueuer, never()).enqueue(any(), any(), any());
        verify(dispatcherRouter, never()).dispatchExternal(any());
        assertThat(executionRecord.completion().isCompletedExceptionally()).isTrue();
        assertThat(executionRecord.snapshot().lastError().code()).isEqualTo(InvocationRouter.OFFLOAD_FAILED_CODE);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"429,429,7", "503,503,7", "504,504,7", "500,502,"})
    void remoteStatusAndRetryAfterSurvive(int upstream, int expected, String retryAfter) {
        ExecutionRecord record = executionRecord("remote", "fn");
        RemoteInvocationException failure = new RemoteInvocationException(
                "http://cloud", upstream, retryAfter, "remote failure");

        handler.failOffloadedExecution("remote", failure);
        handler.completeOffloadedExecution("remote", InvocationResult.success("late"));

        assertThat(record.completion()).hasFailedWithThrowableThat().isSameAs(failure);
        assertThat(record.toOutcome().statusCodeOrNull()).isEqualTo(expected);
        assertThat(record.snapshot().lastError().code())
                .isEqualTo(expected == 504 ? "OFFLOAD_TIMEOUT" : "OFFLOAD_FAILED");
        if (retryAfter == null) {
            assertThat(record.snapshot().headers()).isNullOrEmpty();
        } else {
            assertThat(record.snapshot().headers()).containsEntry("Retry-After", retryAfter);
        }
        verify(enqueuer, never()).enqueue(any(), any(), any());
        verify(dispatcherRouter, never()).dispatchExternal(any());
    }

    @Test
    void ordinaryErrorStillRetries() {
        ExecutionRecord executionRecord = executionRecord("exec-plain", "fn2");
        when(enqueuer.enqueue(any(), any(), any())).thenReturn(true);

        handler.completeExecution("exec-plain", InvocationResult.error("BOOM", "transient"));

        verify(enqueuer).enqueue(any(), any(), any());
        assertThat(executionRecord.completion()).isNotCompleted();
    }

    @Test
    void retrySchedulingErrorConcludesInsteadOfParkingTheRecord() {
        ExecutionRecord executionRecord = executionRecord("exec-retry-error", "fn3");
        when(enqueuer.enqueue(any(), any(), any())).thenThrow(new AssertionError("scheduler failed"));

        assertThatCode(() -> handler.completeExecution(
                "exec-retry-error", InvocationResult.error("BOOM", "transient")))
                .doesNotThrowAnyException();

        assertThat(executionRecord.completion()).isCompleted();
        assertThat(executionRecord.state()).isEqualTo(
                it.unimib.datai.nanofaas.controlplane.execution.ExecutionState.ERROR);
        assertThat(executionStore.getOrNull("exec-retry-error")).isNull();
    }
}
