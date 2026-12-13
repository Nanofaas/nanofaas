package it.unimib.datai.nanofaas.controlplane.service;

import it.unimib.datai.nanofaas.controlplaneapi.service.AdmissionRejectedException;
import it.unimib.datai.nanofaas.controlplaneapi.capacity.DispatchCapacity;
import it.unimib.datai.nanofaas.executionruntimeapi.FunctionGeneration;
import it.unimib.datai.nanofaas.executionruntimeapi.InvocationTask;
import it.unimib.datai.nanofaas.executionruntimeapi.SchedulingTicket;
import it.unimib.datai.nanofaas.executionruntimeapi.TicketId;
import it.unimib.datai.nanofaas.syncqueueapi.SyncQueueConfigSource;
import it.unimib.datai.nanofaas.syncqueueapi.SyncAdmissionPolicy;
import it.unimib.datai.nanofaas.syncqueueapi.SyncQueueRejectReason;
import it.unimib.datai.nanofaas.syncqueueapi.SyncQueueRejectedException;
import it.unimib.datai.nanofaas.scheduler.PendingEntry;
import it.unimib.datai.nanofaas.scheduler.PendingWorkStore;
import it.unimib.datai.nanofaas.scheduler.SchedulerEngine;
import it.unimib.datai.nanofaas.syncqueueapi.SyncQueueAdmissionResult;
import org.springframework.beans.factory.ObjectProvider;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.BiConsumer;
import java.util.function.LongSupplier;

/** Adapts the sync module's admission policy to the shared scheduler. */
public final class EngineSyncQueueGateway implements EngineAdmissionGateway {

    private final SyncQueueConfigSource configSource;
    private final SyncAdmissionPolicy policy;
    private final Consumer<String> onAdmitted;
    private final BiConsumer<String, SyncQueueRejectReason> onRejected;
    // A provider, not a direct reference: see EngineInvocationEnqueuer for why this must be
    // lazy — the engine's own dispatch calls back into a RetryScheduler, and a direct
    // constructor reference here would put this bean on that same cycle whenever it is the
    // active sync admission front.
    private final ObjectProvider<SchedulerEngine> engine;
    private final PendingWorkStore store;
    private final DispatchCapacity capacityRegistry;
    private final LongSupplier sequence;
    private final EngineInvocationEnqueuer.AdmissionProfile profile;
    private final Clock clock;

    public EngineSyncQueueGateway(SyncQueueConfigSource configSource, // NOSONAR (java:S107): composition constructor; each argument is an injected collaborator or limit
                                  SyncAdmissionPolicy policy,
                                  ObjectProvider<SchedulerEngine> engine,
                                  PendingWorkStore store,
                                  DispatchCapacity capacityRegistry,
                                  LongSupplier sequence,
                                  EngineInvocationEnqueuer.AdmissionProfile profile,
                                  Consumer<String> onAdmitted,
                                  BiConsumer<String, SyncQueueRejectReason> onRejected) {
        this(configSource, policy, engine, store, capacityRegistry,
                sequence, profile, onAdmitted, onRejected, Clock.systemUTC());
    }

    EngineSyncQueueGateway(SyncQueueConfigSource configSource, // NOSONAR (java:S107): composition constructor; each argument is an injected collaborator or limit
                          SyncAdmissionPolicy policy,
                          ObjectProvider<SchedulerEngine> engine,
                          PendingWorkStore store,
                          DispatchCapacity capacityRegistry,
                          LongSupplier sequence,
                          EngineInvocationEnqueuer.AdmissionProfile profile,
                          Consumer<String> onAdmitted,
                          BiConsumer<String, SyncQueueRejectReason> onRejected,
                          Clock clock) {
        this.configSource = Objects.requireNonNull(configSource, "configSource must not be null");
        this.policy = Objects.requireNonNull(policy, "policy must not be null");
        this.engine = Objects.requireNonNull(engine, "engine must not be null");
        this.store = Objects.requireNonNull(store, "store must not be null");
        this.capacityRegistry = Objects.requireNonNull(capacityRegistry, "capacityRegistry must not be null");
        this.sequence = Objects.requireNonNull(sequence, "sequence must not be null");
        this.profile = Objects.requireNonNull(profile, "profile must not be null");
        this.onAdmitted = Objects.requireNonNull(onAdmitted, "onAdmitted must not be null");
        this.onRejected = Objects.requireNonNull(onRejected, "onRejected must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Override
    public boolean enabled() {
        // Gated on the resolved admission profile, not the runtime flag alone:
        // sync-queue.enabled defaults to true and the sync-queue module is enabled by default,
        // so without this gate the both-modules default artefact (admissionProfile ==
        // FUNCTION_QUEUE) would run every sync invocation through this gateway.
        return profile == EngineInvocationEnqueuer.AdmissionProfile.SYNC_QUEUE && configSource.syncQueueEnabled();
    }

    @Override
    public int retryAfterSeconds() {
        return configSource.syncQueueRetryAfterSeconds();
    }

    @Override
    public void enqueueOrThrow(InvocationTask task) {
        SyncQueueRejectReason reason = offer(task, clock.instant(),
                capacityRegistry.activeGeneration(task.functionName()));
        if (reason != null) {
            throw rejection(reason);
        }
    }

    @Override
    public AdmissionRejectedException queueTimeout() {
        return rejection(SyncQueueRejectReason.TIMEOUT);
    }

    private SyncQueueRejectedException rejection(SyncQueueRejectReason reason) {
        return new SyncQueueRejectedException(reason, retryAfterSeconds());
    }

    private SyncQueueRejectReason offer(InvocationTask task, Instant notBefore, FunctionGeneration generation) {
        SyncQueueRejectReason reason = tryEnqueue(task, notBefore, generation);
        if (reason == null) {
            onAdmitted.accept(task.functionName());
        } else {
            onRejected.accept(task.functionName(), reason);
        }
        return reason;
    }

    private SyncQueueRejectReason tryEnqueue(InvocationTask task, Instant notBefore, FunctionGeneration generation) {
        Instant now = clock.instant();
        Instant deadline = now.plus(configSource.syncQueueMaxQueueWait());
        // A delayed retry that may not start before its queue deadline would only wait to expire
        // as a QUEUE_TIMEOUT, hiding the function's own answer: refuse it, and the execution
        // concludes with that answer. Expiry wins at equality, as it does in the queue.
        if (notBefore.isAfter(now) && !notBefore.isBefore(deadline)) {
            return SyncQueueRejectReason.TIMEOUT;
        }
        // Valid as a sync-scoped depth only because enabled() now confines this gateway to the
        // SYNC_QUEUE profile: nothing else admits into the engine while it is active, so
        // store.pendingCount() is the sync queue's depth.
        //
        // Deliberately read OUTSIDE the engine's gate, unlike every other use of the store: this
        // is the admission estimate, and the gate is taken by the engine.enqueue below it. The
        // read is therefore an unprotected snapshot of a store that the engine loop mutates
        // concurrently — see PendingWorkStore.pendingCount()'s own note. Nothing is decided on
        // it: it feeds a threshold, and the cap that binds is the store's own, applied under the
        // gate inside enqueue() — which is also why the sync admission profile's max-depth
        // (SchedulerConfiguration.pendingWorkStore) is the real limit here, not this number.
        int pendingDepth = store.pendingCount();
        SyncQueueAdmissionResult result = policy.evaluate(task.functionName(), pendingDepth, now);
        if (!result.accepted()) {
            return result.reason();
        }
        if (generation == null) {
            return SyncQueueRejectReason.DEPTH;
        }
        TicketId id = new TicketId(task.executionId(), task.attempt());
        SchedulingTicket ticket = new SchedulingTicket(id, generation, sequence.getAsLong(), now, notBefore, deadline);
        // PendingWorkStore's own cap is the hard depth limit: its maxPending is sync-queue.max-depth
        // whenever this profile is active (SchedulerConfiguration.pendingWorkStore), and
        // store.offer() runs under the engine's gate, so every admission is serialized against
        // the same atomic cap.
        int functionCap = task.functionSpec() != null && task.functionSpec().queueSize() != null
                ? Math.max(1, task.functionSpec().queueSize()) : Integer.MAX_VALUE;
        if (!engine.getObject().enqueue(new PendingEntry(ticket, task), functionCap)) {
            // Includes a generation removed after the lookup above: the engine re-checks it under
            // its gate and refuses the ticket before inserting it.
            return SyncQueueRejectReason.DEPTH;
        }
        return null;
    }

    public boolean enqueue(InvocationTask task) {
        return enqueue(task, clock.instant());
    }

    @Override
    public boolean enqueue(InvocationTask task, Instant notBefore) {
        return enqueue(task, notBefore, capacityRegistry.activeGeneration(task.functionName()));
    }

    @Override
    public boolean enqueue(InvocationTask task, Instant notBefore, FunctionGeneration generation) {
        return offer(task, notBefore, generation) == null;
    }

    @Override
    public void recordDispatched(String functionName, Instant now) {
        policy.recordDispatched(functionName, now);
    }

    @Override
    public void functionRemoved(String functionName) {
        policy.functionRemoved(functionName);
    }
}
