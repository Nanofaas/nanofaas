package it.unimib.datai.nanofaas.controlplane.service;

import it.unimib.datai.nanofaas.controlplaneapi.service.AdmissionGateway;
import it.unimib.datai.nanofaas.controlplaneapi.service.InvocationEnqueuer;
import it.unimib.datai.nanofaas.executionruntimeapi.RetryScheduler;
import it.unimib.datai.nanofaas.controlplaneapi.capacity.DispatchCapacity;
import it.unimib.datai.nanofaas.executionruntimeapi.FunctionGeneration;
import it.unimib.datai.nanofaas.executionruntimeapi.InvocationTask;
import it.unimib.datai.nanofaas.executionruntimeapi.SchedulingTicket;
import it.unimib.datai.nanofaas.executionruntimeapi.TicketId;
import it.unimib.datai.nanofaas.scheduler.PendingEntry;
import it.unimib.datai.nanofaas.scheduler.SchedulerEngine;
import it.unimib.datai.nanofaas.controlplane.execution.ExecutionRecord;
import it.unimib.datai.nanofaas.controlplane.execution.ExecutionStore;

import org.springframework.beans.factory.ObjectProvider;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * The single admission/retry front door onto the composed {@link SchedulerEngine}, regardless
 * of how many {@code SchedulingStrategy} beans are on the classpath.
 *
 * <p>Initial admissions use the admission clock; retries carry their eligibility instant.
 * <ul>
 *   <li>{@link AdmissionProfile#FUNCTION_QUEUE} — admits straight into the engine: no
 *       depth/wait-time gate beyond the per-function cap the engine checks atomically with
 *       admission ({@link SchedulerEngine#enqueue(PendingEntry, int)}).</li>
 *   <li>{@link AdmissionProfile#SYNC_QUEUE} — a fresh sync admission goes through
 *       {@link AdmissionGateway#enqueueOrThrow} directly, never through this class. Retries
 *       ({@link #enqueue(InvocationTask, Instant, Runnable)}) and, when async invocation is
 *       explicitly enabled, async admissions ({@link #enqueue(InvocationTask)}) delegate to the
 *       same gateway, and so to the same gate.</li>
 *   <li>{@link AdmissionProfile#DIRECT} — no queue module resolved for admission; refuses.</li>
 * </ul>
 */
public final class EngineInvocationEnqueuer implements InvocationEnqueuer, RetryScheduler {

    /**
     * The scheduler's product-compatibility surface: three admission profiles, resolved once at
     * startup by {@code SchedulerConfiguration}. Lives here (in {@code controlplane.service})
     * rather than in {@code controlplane.config} so that package depends on this one and not the
     * other way around — {@code SchedulerConfiguration} already has to reference
     * {@code EngineInvocationEnqueuer}/{@code EngineAdmissionGateway} directly.
     */
    public enum AdmissionProfile { FUNCTION_QUEUE, SYNC_QUEUE, DIRECT }

    // A provider, not a direct reference: SchedulerEngine's own dispatch calls back into the
    // core's InvocationDispatch, which needs a RetryScheduler (this bean) to schedule retries —
    // a direct constructor reference here would make the engine bean depend on itself through
    // this class. Resolved lazily, only when admission actually runs, well after the container
    // has finished wiring both beans.
    private final ObjectProvider<SchedulerEngine> engine;
    private final DispatchCapacity capacityRegistry;
    private final LongSupplier sequence;
    private final AdmissionProfile profile;
    private final boolean asyncEnabled;
    private final ObjectProvider<EngineAdmissionGateway> admissionGateway;
    private final Clock clock;
    private final ExecutionStore executions;

    public EngineInvocationEnqueuer(ObjectProvider<SchedulerEngine> engine, DispatchCapacity capacityRegistry,
            LongSupplier sequence, AdmissionProfile profile, boolean asyncEnabled,
            ObjectProvider<EngineAdmissionGateway> admissionGateway, Clock clock, ExecutionStore executions) {
        this.executions = Objects.requireNonNull(executions, "executions must not be null");
        this.engine = Objects.requireNonNull(engine, "engine must not be null");
        this.capacityRegistry = Objects.requireNonNull(capacityRegistry, "capacityRegistry must not be null");
        this.sequence = Objects.requireNonNull(sequence, "sequence must not be null");
        this.profile = Objects.requireNonNull(profile, "profile must not be null");
        this.asyncEnabled = asyncEnabled;
        this.admissionGateway = Objects.requireNonNull(admissionGateway, "admissionGateway must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Override
    public QueueStrategy queueStrategy() {
        return profile == AdmissionProfile.FUNCTION_QUEUE ? QueueStrategy.FUNCTION_QUEUE : QueueStrategy.DIRECT;
    }

    @Override
    public boolean supportsAsync() {
        return asyncEnabled;
    }

    @Override
    public boolean enqueue(InvocationTask task) {
        if (profile == AdmissionProfile.SYNC_QUEUE) {
            EngineAdmissionGateway gateway = admissionGateway.getIfAvailable();
            return gateway != null && gateway.enqueue(task, clock.instant());
        }
        if (profile != AdmissionProfile.FUNCTION_QUEUE) {
            return false;
        }
        return admitDirect(task, clock.instant(), capacityRegistry.activeGeneration(task.functionName()));
    }

    @Override
    public boolean enqueue(InvocationTask task, Instant notBefore, Runnable onRejected) {
        ExecutionRecord record = executions.getOrNull(task.executionId());
        FunctionGeneration generation = capacityRegistry.activeGeneration(task.functionName());
        if (!retryIsLive(record, task, generation)) return false;
        boolean accepted;
        if (profile == AdmissionProfile.SYNC_QUEUE) {
            EngineAdmissionGateway gateway = admissionGateway.getIfAvailable();
            accepted = gateway != null && gateway.enqueue(task, notBefore, generation);
        } else {
            accepted = profile == AdmissionProfile.FUNCTION_QUEUE && admitDirect(task, notBefore, generation);
        }
        if (accepted && !retryIsLive(record, task, generation)) {
            // Acceptance transferred ownership to the engine. Withdrawal settles through
            // its queue lifecycle even if a terminal callback won during insertion.
            engine.getObject().remove(new TicketId(task.executionId(), task.attempt()));
        }
        return accepted;
    }

    @SuppressWarnings("ReferenceEquality") // The record identity must survive publication.
    private boolean retryIsLive(ExecutionRecord record, InvocationTask task, FunctionGeneration generation) {
        if (generation == null || !generation.equals(capacityRegistry.activeGeneration(task.functionName()))) return false;
        if (record == null || executions.getOrNull(task.executionId()) != record) return false;
        synchronized (record) {
            return !record.isTerminal() && record.task().attempt() == task.attempt()
                    && generation.equals(record.currentGeneration());
        }
    }

    @Override
    public boolean isQueueFull(String functionName) {
        // Advisory only (enqueue remains authoritative).
        return profile == AdmissionProfile.FUNCTION_QUEUE
                && engine.getObject().isQueueFull(functionName);
    }

    private boolean admitDirect(InvocationTask task, Instant notBefore, FunctionGeneration generation) {
        int cap = task.functionSpec() != null && task.functionSpec().queueSize() != null
                ? Math.max(1, task.functionSpec().queueSize())
                : Integer.MAX_VALUE;
        if (generation == null) {
            return false;
        }
        Instant now = clock.instant();
        TicketId id = new TicketId(task.executionId(), task.attempt());
        SchedulingTicket ticket = new SchedulingTicket(id, generation, sequence.getAsLong(), now, notBefore, null);
        // The engine re-checks the generation under its gate, so a removal that completed after
        // the lookup above refuses this ticket instead of stranding it.
        return engine.getObject().enqueue(new PendingEntry(ticket, task), cap);
    }
}
