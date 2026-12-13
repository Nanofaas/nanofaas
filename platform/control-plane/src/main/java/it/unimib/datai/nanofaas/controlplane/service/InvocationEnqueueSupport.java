package it.unimib.datai.nanofaas.controlplane.service;

import it.unimib.datai.nanofaas.controlplane.execution.ExecutionRecord;
import it.unimib.datai.nanofaas.controlplaneapi.capacity.QueueFullException;
import it.unimib.datai.nanofaas.executionruntimeapi.InvocationTask;

import java.util.function.Predicate;

final class InvocationEnqueueSupport {

    private InvocationEnqueueSupport() {
    }

    static void enqueueOrThrow(Predicate<InvocationTask> enqueue, Metrics metrics, ExecutionRecord executionRecord) {
        InvocationTask task = executionRecord.prepareForQueue();
        boolean enqueued;
        try {
            enqueued = enqueue.test(task);
        } catch (RuntimeException | Error failure) { // NOSONAR (java:S1181): owned resources must be released or failed on an Error too
            task.releaseQueuedInput();
            throw failure;
        }
        if (!enqueued) {
            task.releaseQueuedInput();
            metrics.queueRejected(task.functionName());
            metrics.refused(task.functionName(), task.kind());
            throw new QueueFullException();
        }
        metrics.enqueue(task.functionName());
        metrics.admitted(task.functionName(), task.kind());
    }

    /**
     * Runs the admission flow for a freshly created execution: enqueue/dispatch, then
     * publish the idempotency claim; on failure abandon the claim and rethrow.
     * No-op when the lookup is a replay of an existing execution.
     */
    static void admitIfNew(InvocationExecutionFactory.ExecutionLookup lookup,
                           Runnable admissionAction) {
        if (!lookup.isNew()) {
            return;
        }
        try {
            admissionAction.run();
            lookup.publishAdmission();
        } catch (RuntimeException | Error ex) { // NOSONAR (java:S1181): owned resources must be released or failed on an Error too
            lookup.abandonAdmission();
            throw ex;
        }
    }
}
