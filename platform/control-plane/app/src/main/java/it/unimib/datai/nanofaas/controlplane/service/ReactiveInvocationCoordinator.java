package it.unimib.datai.nanofaas.controlplane.service;

import it.unimib.datai.nanofaas.controlplaneapi.service.InvocationEnqueuer;
import it.unimib.datai.nanofaas.controlplane.execution.PhysicalInput;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.common.model.InvocationResponse;
import it.unimib.datai.nanofaas.common.model.InvocationResult;
import it.unimib.datai.nanofaas.controlplane.capacity.WaiterCapacity;
import it.unimib.datai.nanofaas.controlplane.execution.ExecutionRecord;
import it.unimib.datai.nanofaas.controlplane.execution.Outcome;
import it.unimib.datai.nanofaas.controlplaneapi.routing.OffloadContext;
import it.unimib.datai.nanofaas.controlplaneapi.routing.RemoteInvocationException;
import it.unimib.datai.nanofaas.controlplane.offload.NoOpOffloadGateway;
import it.unimib.datai.nanofaas.controlplaneapi.routing.InvocationRouter;
import it.unimib.datai.nanofaas.controlplaneapi.routing.OffloadTrigger;
import it.unimib.datai.nanofaas.executionruntimeapi.InvocationTask;
import it.unimib.datai.nanofaas.controlplaneapi.service.AdmissionGateway;
import it.unimib.datai.nanofaas.controlplaneapi.service.AdmissionRejectedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

@Service
@SuppressWarnings("FutureReturnValueIgnored") // Completion is observed through the shared execution record.
public final class ReactiveInvocationCoordinator {
    private static final Logger log = LoggerFactory.getLogger(ReactiveInvocationCoordinator.class);

    private final InvocationEnqueuer enqueuer;
    private final Metrics metrics;
    private final AdmissionGateway admissionGateway;
    private final InvocationRouter offloadGateway;
    private final ExecutionCompletionHandler completionHandler;
    private final InvocationResponseMapper responseMapper;
    private final WaiterCapacity waiterCapacity;

    @org.springframework.beans.factory.annotation.Autowired
    public ReactiveInvocationCoordinator(@Nullable InvocationEnqueuer enqueuer,
                                         Metrics metrics,
                                         @Nullable AdmissionGateway admissionGateway,
                                         @Nullable InvocationRouter offloadGateway,
                                         ExecutionCompletionHandler completionHandler,
                                         InvocationResponseMapper responseMapper,
                                         WaiterCapacity waiterCapacity) {
        this.enqueuer = enqueuer == null ? NoOpInvocationEnqueuer.INSTANCE : enqueuer;
        this.metrics = metrics;
        this.admissionGateway = admissionGateway == null ? DisabledAdmissionGateway.INSTANCE : admissionGateway;
        this.offloadGateway = offloadGateway == null ? NoOpOffloadGateway.INSTANCE : offloadGateway;
        this.completionHandler = completionHandler;
        this.responseMapper = responseMapper;
        this.waiterCapacity = waiterCapacity;
    }

    public Mono<SyncInvocation> invoke(InvocationExecutionFactory.ExecutionLookup lookup,
                                       FunctionSpec spec,
                                       Integer timeoutOverrideMs) {
        return invoke(lookup, spec, timeoutOverrideMs, OffloadContext.none());
    }

    public Mono<SyncInvocation> invoke(InvocationExecutionFactory.ExecutionLookup lookup,
                                       FunctionSpec spec,
                                       Integer timeoutOverrideMs,
                                       OffloadContext offloadContext) {
        WaiterCapacity.Waiter waiter = reserveWaiter(lookup, spec);
        try {
            return invokeAttached(lookup, spec, timeoutOverrideMs, offloadContext)
                    .doFinally(ignored -> waiter.close());
        } catch (RuntimeException | Error failure) { // NOSONAR (java:S1181): owned resources must be released or failed on an Error too
            waiter.close();
            throw failure;
        }
    }

    private WaiterCapacity.Waiter reserveWaiter(
            InvocationExecutionFactory.ExecutionLookup lookup, FunctionSpec spec) {
        try {
            return switch (lookup) {
                case InvocationExecutionFactory.ExecutionLookup.Settled _,
                     InvocationExecutionFactory.ExecutionLookup.Gone _ -> waiterCapacity.reserve(spec.name());
                case InvocationExecutionFactory.ExecutionLookup.Live _,
                     InvocationExecutionFactory.ExecutionLookup.Fresh _ ->
                        waiterCapacity.reserve(lookup.executionRecord().currentGeneration());
            };
        } catch (RuntimeException | Error failure) { // NOSONAR (java:S1181): owned resources must be released or failed on an Error too
            if (lookup.isNew()) {
                lookup.abandonAdmission();
            }
            throw failure;
        }
    }

    private Mono<SyncInvocation> invokeAttached(
            InvocationExecutionFactory.ExecutionLookup lookup,
            FunctionSpec spec,
            Integer timeoutOverrideMs,
            OffloadContext offloadContext) {
        switch (lookup) {
            // The key found an execution that is already over: the mutable record is gone, but
            // the outcome the replay needs is not. Retaining it is why ExecutionRecord.toOutcome()
            // keeps the payload for keyed executions.
            case InvocationExecutionFactory.ExecutionLookup.Settled(String executionId, Outcome outcome) -> {
                return Mono.just(new SyncInvocation(responseMapper.terminalResponse(executionId, outcome),
                        null, outcome.executionNode()));
            }
            // Concluded, but the outcome payload was evicted: the replay does not re-run the
            // function, it returns 410 Gone.
            case InvocationExecutionFactory.ExecutionLookup.Gone(String executionId) -> {
                return Mono.error(new OutcomeGoneException(executionId));
            }
            case InvocationExecutionFactory.ExecutionLookup.Live _,
                 InvocationExecutionFactory.ExecutionLookup.Fresh _ -> {
                // Still running, or new: served from the live record below.
            }
        }

        ExecutionRecord executionRecord = lookup.executionRecord();
        InvocationResponse replay = responseMapper.terminalResponse(executionRecord);
        if (replay != null) {
            return Mono.just(new SyncInvocation(replay,null,executionRecord.executionNode()));
        }

        int timeoutMs = timeoutOverrideMs == null ? spec.timeoutMs() : timeoutOverrideMs;
        AtomicReference<String> offloadedTarget = new AtomicReference<>();
        try {
            InvocationEnqueueSupport.admitIfNew(lookup,
                    () -> admit(executionRecord, spec, offloadContext, offloadedTarget));
        } catch (RuntimeException ex) {
            return Mono.error(ex);
        }

        // suppressCancel=true: a single subscriber's timeout/disconnect must not cancel
        // the shared completion future other idempotent waiters depend on.
        return Mono.fromFuture(executionRecord.completion(), true)
                // offload failures complete the future exceptionally; make sure the
                // typed exception survives any CompletionException wrapping
                .onErrorMap(java.util.concurrent.CompletionException.class,
                        ex -> ex.getCause() != null ? ex.getCause() : ex)
                .map(result -> {
                    if (result.error() != null && "QUEUE_TIMEOUT".equals(result.error().code())) {
                        throw admissionGateway.queueTimeout();
                    }
                    return new SyncInvocation(responseMapper.toResponse(executionRecord, result), offloadedTarget.get(),executionRecord.executionNode());
                })
                .timeout(Duration.ofMillis(timeoutMs), Mono.defer(() -> {
                    // Per-waiter timeout (ADR 0001 §5, invariant I1): this waiter's own budget
                    // elapsed, so only its wait ends with the documented 408/timeout response.
                    // The shared record, key, store, lease, budget and counters are untouched;
                    // the shared execution keeps running and its real result is what a later
                    // poll/replay observes. The waiter timeout is recorded on its own counter,
                    // never as a backend error.
                    metrics.timeout(executionRecord.task().functionName());
                    return Mono.just(SyncInvocation.waiterTimeout(responseMapper.timeoutResponse(executionRecord), offloadedTarget.get(),executionRecord.executionNode()));
                }))
                .onErrorResume(ex -> !(ex instanceof AdmissionRejectedException) && !(ex instanceof RemoteInvocationException), ex -> {
                    log.warn("Execution {} completed exceptionally", executionRecord.executionId(), ex);
                    String message = ex.getMessage() != null ? ex.getMessage() : ex.toString();
                    InvocationResult failure = InvocationResult.error("EXECUTION_FAILED", message);
                    // Conclude the execution through the completion handler, not by marking the
                    // record terminal here: every terminal marker must conclude the shared future
                    // and settle the store (invariant I1/I3), and this branch used to mark the
                    // record ERROR while leaving it un-settled (P05). completeExecution is a no-op
                    // on an already-settled record, so the waiter still gets the error response.
                    completionHandler.completeExecution(executionRecord.executionId(), failure);
                    return Mono.just(new SyncInvocation(responseMapper.toResponse(executionRecord, failure), offloadedTarget.get(), executionRecord.executionNode()));
                });
    }

    /**
     * Admission action: offload eagerly (per-function policy), else try local
     * admission; on sync-queue pressure rejection (DEPTH/EST_WAIT) offload instead
     * of propagating the 429. Requests received via offload are never re-offloaded.
     */
    private void admit(ExecutionRecord executionRecord,
                       FunctionSpec spec,
                       OffloadContext context,
                       AtomicReference<String> offloadedTarget) {
        var route = offloadGateway.planRoute(executionRecord.task(), context);
        // Existing external gateways and Mockito mocks may have no planned decision.
        if(route!=null && route.kind()!=it.unimib.datai.nanofaas.executionruntimeapi.PlannedInvocationRoute.Kind.LEGACY) {
            executionRecord.pinPlannedRoute(route);
            switch(route.kind()) {
                case REJECT -> throw new it.unimib.datai.nanofaas.controlplaneapi.routing.PlannedRouteRejectedException(route.reason());
                case LOCAL -> admitLocally(executionRecord);
                case LOCAL_THEN_CLOUD -> {
                    if(context.offloadedHop()) throw new it.unimib.datai.nanofaas.controlplaneapi.routing.PlannedRouteRejectedException("second hop forbidden");
                    try {
                        admitLocally(executionRecord);
                    } catch(AdmissionRejectedException ex) {
                        if(pressureTrigger(ex.pressure())==null) throw ex;
                        startOffload(executionRecord,spec,pressureTrigger(ex.pressure()),context,offloadedTarget);
                    } catch(it.unimib.datai.nanofaas.controlplaneapi.capacity.QueueFullException ex) {
                        startOffload(executionRecord,spec,OffloadTrigger.DEPTH,context,offloadedTarget);
                    }
                }
                case REMOTE -> {
                    if(context.offloadedHop()) throw new it.unimib.datai.nanofaas.controlplaneapi.routing.PlannedRouteRejectedException("second hop forbidden");
                    startOffload(executionRecord,spec,OffloadTrigger.EAGER,context,offloadedTarget);
                }
                default -> throw new IllegalStateException("unexpected planned route");
            }
            return;
        }
        boolean offloadable = !context.offloadedHop() && offloadGateway.enabled();
        if (offloadable && offloadGateway.shouldOffloadEagerly(spec)) {
            startOffload(executionRecord, spec, OffloadTrigger.EAGER, context, offloadedTarget);
            return;
        }
        try {
            admitLocally(executionRecord);
        } catch (AdmissionRejectedException ex) {
            OffloadTrigger trigger = pressureTrigger(ex.pressure());
            if (offloadable && trigger != null && offloadGateway.shouldOffloadOnPressure(spec)) {
                startOffload(executionRecord, spec, trigger, context, offloadedTarget);
                return;
            }
            throw ex;
        }
    }

    /**
     * Whether a full async queue would certainly refuse this invocation, so a caller may
     * skip building an execution it is about to abandon. False wherever admission can
     * end somewhere other than that queue: the sync queue owns admission when loaded,
     * and an eagerly offloaded function never reaches a local queue at all. Pressure
     * offload is not a case here - it triggers on AdmissionRejectedException, which the
     * async queue never throws.
     */
    public boolean queueFullMeansRefusal(FunctionSpec spec) {
        if (offloadGateway.hasPlannedRouting(spec) || admissionGateway.enabled() || enqueuer.queueStrategy() != InvocationEnqueuer.QueueStrategy.FUNCTION_QUEUE) {
            return false;
        }
        return !offloadGateway.enabled() || !offloadGateway.shouldOffloadEagerly(spec);
    }

    private void admitLocally(ExecutionRecord executionRecord) {
        if (admissionGateway.enabled()) {
            InvocationTask queuedTask = executionRecord.prepareForQueue();
            String functionName = queuedTask.functionName();
            try {
                admissionGateway.enqueueOrThrow(queuedTask);
            } catch (AdmissionRejectedException refused) {
                // A refusal of the sync door, booked where the function queue's would be.
                queuedTask.releaseQueuedInput();
                metrics.queueRejected(functionName);
                metrics.refused(functionName, queuedTask.kind());
                throw refused;
            } catch (RuntimeException | Error failure) { // NOSONAR (java:S1181): owned resources must be released or failed on an Error too
                queuedTask.releaseQueuedInput();
                throw failure;
            }
            metrics.enqueue(functionName);
            metrics.admitted(functionName, queuedTask.kind());
        } else if (enqueuer.queueStrategy() == InvocationEnqueuer.QueueStrategy.FUNCTION_QUEUE) {
            InvocationEnqueueSupport.enqueueOrThrow(enqueuer::enqueue, metrics, executionRecord);
        } else {
            metrics.admitted(executionRecord.task().functionName(), executionRecord.task().kind());
            // Direct admission: the core acquires the capacity lease and bounds the work;
            // no room -> QueueFullException (429), never an implicit unbounded queue.
            completionHandler.dispatchDirect(executionRecord.task());
        }
    }

    private void startOffload(ExecutionRecord executionRecord,
                              FunctionSpec spec,
                              OffloadTrigger trigger,
                              OffloadContext context,
                              AtomicReference<String> offloadedTarget) {
        var decision=executionRecord.plannedRoute();
        var route=decision!=null && decision.kind()==it.unimib.datai.nanofaas.executionruntimeapi.PlannedInvocationRoute.Kind.LOCAL_THEN_CLOUD?decision.cloudFallback():decision;
        String target = route!=null && route.kind()==it.unimib.datai.nanofaas.executionruntimeapi.PlannedInvocationRoute.Kind.REMOTE?route.targetUrl():offloadGateway.targetUrl(spec);
        offloadedTarget.set(target);
        // Bypasses the local queue entirely: no local concurrency slots are consumed,
        // so completion goes through the offload-specific path (no slot release, no retry).
        PhysicalInput physicalInput;
        synchronized (executionRecord) { // NOSONAR (java:S2445): this object is its own monitor by design; every path locks the same instance
            if (executionRecord.isTerminal()) return;
            // Not try-with-resources (java:S2095): the remote call owns the input until its
            // terminal signal; it is closed on a failed invokeRemote or in whenComplete below.
            physicalInput = executionRecord.openPhysicalInput(executionRecord.task()); // NOSONAR
        }
        java.util.concurrent.CompletableFuture<InvocationResult> remote;
        try {
            remote = route!=null && route.kind()==it.unimib.datai.nanofaas.executionruntimeapi.PlannedInvocationRoute.Kind.REMOTE
                    ? Flux.from(offloadGateway.invokePlannedRemote(physicalInput.task(), route, context, spec.timeoutMs()))
                            .single()
                            .map(answer -> {
                                if (route.executionNode().equals(answer.executionNode())) {
                                    executionRecord.attributeExecutionNode(answer.executionNode());
                                }
                                return answer.result();
                            }).toFuture()
                    : Flux.from(offloadGateway.invokeRemote(physicalInput.task(), trigger, context, spec.timeoutMs()))
                            .single().toFuture();
        } catch (RuntimeException | Error failure) { // NOSONAR (java:S1181): owned resources must be released or failed on an Error too
            physicalInput.close();
            throw failure;
        }
        // Administrative cancellation concludes only the local execution view. The raw remote
        // publisher may ignore cancellation and still retain the physical request, so it owns
        // the input until its own terminal signal rather than until this cancelable view closes.
        java.util.concurrent.CompletableFuture<Void> cancellationView = new java.util.concurrent.CompletableFuture<>();
        executionRecord.attachDispatchHandle(cancellationView);
        remote.whenComplete((result, ex) -> {
            try {
                if (ex == null) {
                    completionHandler.completeOffloadedExecution(executionRecord.executionId(), result);
                } else {
                    String detail = ex.getMessage() != null ? ex.getMessage() : ex.toString();
                    RemoteInvocationException failure = ex instanceof RemoteInvocationException ofe
                            ? ofe : new RemoteInvocationException(target, false, detail);
                    completionHandler.failOffloadedExecution(executionRecord.executionId(), failure);
                }
            } finally {
                try {
                    physicalInput.close();
                } finally {
                    cancellationView.complete(null);
                }
            }
        });
    }

    private static OffloadTrigger pressureTrigger(AdmissionRejectedException.Pressure pressure) {
        return switch (pressure) {
            case CAPACITY -> OffloadTrigger.DEPTH;
            case WAIT -> OffloadTrigger.EST_WAIT;
            case NONE -> null;
        };
    }
}
