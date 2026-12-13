package it.unimib.datai.nanofaas.controlplane.service;

import it.unimib.datai.nanofaas.controlplaneapi.service.InvocationEnqueuer;
import it.unimib.datai.nanofaas.common.model.ExecutionStatus;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.common.model.InvocationRequest;
import it.unimib.datai.nanofaas.common.model.InvocationResponse;
import it.unimib.datai.nanofaas.common.model.InvocationResult;
import it.unimib.datai.nanofaas.controlplane.execution.ExecutionRecord;
import it.unimib.datai.nanofaas.executionruntimeapi.InvocationKind;
import it.unimib.datai.nanofaas.controlplaneapi.capacity.QueueFullException;
import it.unimib.datai.nanofaas.controlplane.execution.ExecutionStore;
import it.unimib.datai.nanofaas.controlplane.execution.Outcome;
import it.unimib.datai.nanofaas.controlplane.registry.FunctionNotFoundException;
import it.unimib.datai.nanofaas.controlplane.registry.FunctionService;
import it.unimib.datai.nanofaas.controlplaneapi.routing.OffloadContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

@Service
public class InvocationService {

    private final FunctionService functionService;
    private final InvocationEnqueuer enqueuer;
    private final ExecutionStore executionStore;
    private final Metrics metrics;
    private final ExecutionCompletionHandler completionHandler;
    private final InvocationExecutionFactory executionFactory;
    private final InvocationResponseMapper responseMapper;
    private final ReactiveInvocationCoordinator reactiveCoordinator;

    @Autowired
    public InvocationService(FunctionService functionService,
                             @Nullable InvocationEnqueuer enqueuer,
                             ExecutionStore executionStore,
                             Metrics metrics,
                             ExecutionCompletionHandler completionHandler,
                             InvocationExecutionFactory executionFactory,
                             InvocationResponseMapper responseMapper,
                             ReactiveInvocationCoordinator reactiveCoordinator) {
        this.functionService = functionService;
        this.enqueuer = enqueuer == null ? NoOpInvocationEnqueuer.INSTANCE : enqueuer;
        this.executionStore = executionStore;
        this.metrics = metrics;
        this.completionHandler = completionHandler;
        this.executionFactory = executionFactory;
        this.responseMapper = responseMapper;
        this.reactiveCoordinator = reactiveCoordinator;
    }

    public Mono<SyncInvocation> invokeSyncReactive(String functionName,
                                                   InvocationRequest request,
                                                   String idempotencyKey,
                                                   String traceId,
                                                   Integer timeoutOverrideMs) {
        return invokeSyncReactive(functionName, request, idempotencyKey, traceId, timeoutOverrideMs, OffloadContext.none());
    }

    public Mono<SyncInvocation> invokeSyncReactive(String functionName,
                                                   InvocationRequest request,
                                                   String idempotencyKey,
                                                   String traceId,
                                                   Integer timeoutOverrideMs,
                                                   OffloadContext offloadContext) {
        record Prepared(FunctionSpec spec, InvocationExecutionFactory.ExecutionLookup lookup) {}
        java.util.concurrent.Callable<Prepared> prepare = () -> {
            FunctionSpec spec = functionService.get(functionName).orElseThrow(FunctionNotFoundException::new);
            refuseEarlyIfQueueFull(functionName, spec, idempotencyKey, InvocationKind.SYNC);
            return new Prepared(spec,
                    executionFactory.createOrReuseExecution(functionName, spec, request, idempotencyKey, traceId,
                            InvocationKind.SYNC));
        };
        // Hop only when there is something to hop for. createOrReuseExecution parks
        // only inside its idempotency loop, and returns on its first branch without
        // touching a lock when there is no key; the rest of the block is a rate
        // check, a map lookup and a queue check. So an invocation without a key has
        // nothing that must leave the event loop, and sending it to boundedElastic
        // anyway costs a thread handoff per request - 6.1us measured against 0.085us
        // of work, seventy times the thing it protects.
        //
        // Requests that will be refused paid it too, which is the part worth
        // removing: deciding a 429 should not need a second thread.
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return Mono.fromCallable(prepare)
                    .flatMap(p -> reactiveCoordinator.invoke(p.lookup(), p.spec(), timeoutOverrideMs, offloadContext));
        }
        // A keyed execution is prepared on another thread, so its caller can go away in between.
        // The value is then dropped unseen (Reactor neither emits it nor reports it discarded), and the
        // coordinator - where a new execution is otherwise published or abandoned - never runs:
        // the key claim would stay pending until max-lifetime, with every duplicate of that key
        // polling for it. Whoever takes the value out of `owned` owns its fate: the coordinator,
        // or the cancellation, which abandons it.
        AtomicReference<Prepared> owned = new AtomicReference<>();
        AtomicBoolean cancelled = new AtomicBoolean();
        return Mono.fromCallable(() -> {
                    Prepared p = prepare.call();
                    owned.set(p);
                    if (cancelled.get() && owned.compareAndSet(p, null)) {
                        p.lookup().abandonAdmission();
                    }
                    return p;
                })
                .subscribeOn(Schedulers.boundedElastic())
                .doOnCancel(() -> {
                    cancelled.set(true);
                    Prepared dropped = owned.getAndSet(null);
                    if (dropped != null) {
                        dropped.lookup().abandonAdmission();
                    }
                })
                .flatMap(p -> owned.compareAndSet(p, null)
                        ? reactiveCoordinator.invoke(p.lookup(), p.spec(), timeoutOverrideMs, offloadContext)
                        : Mono.empty());
    }

    public InvocationResponse invokeAsync(String functionName,
                                          InvocationRequest request,
                                          String idempotencyKey,
                                          String traceId) {
        FunctionSpec spec = functionService.get(functionName).orElseThrow(FunctionNotFoundException::new);
        if (!enqueuer.supportsAsync()) {
            throw new AsyncQueueUnavailableException();
        }
        refuseEarlyIfQueueFull(functionName, spec, idempotencyKey, InvocationKind.ASYNC);

        InvocationExecutionFactory.ExecutionLookup lookup =
                executionFactory.createOrReuseExecution(functionName, spec, request, idempotencyKey, traceId,
                        InvocationKind.ASYNC);

        // A key that found an execution already over is answered from what is left of it, the
        // same way the sync coordinator does (ReactiveInvocationCoordinator.invoke).
        switch (lookup) {
            case InvocationExecutionFactory.ExecutionLookup.Settled(String executionId, Outcome outcome) -> {
                return responseMapper.terminalResponse(executionId, outcome);
            }
            // Outcome evicted for capacity: the replay does not re-run the function, it returns 410.
            case InvocationExecutionFactory.ExecutionLookup.Gone(String executionId) ->
                    throw new OutcomeGoneException(executionId);
            case InvocationExecutionFactory.ExecutionLookup.Live _,
                 InvocationExecutionFactory.ExecutionLookup.Fresh _ -> {
                // Still running, or new: answered from the live record below.
            }
        }

        ExecutionRecord executionRecord = lookup.executionRecord();

        // replay is a component that checks if the execution has already completed and returns the appropriate response if so.
        // If replay is not null, it means the execution has already completed, and we can return the terminal response immediately.
        // replay is stored in a variable to avoid calling responseMapper.terminalResponse(record) multiple times, which could be inefficient.
        InvocationResponse replay = responseMapper.terminalResponse(executionRecord);
        if (replay != null) {
            return replay;
        }

        // If the execution is new (not a replay), we need to enqueue it for processing.
        InvocationEnqueueSupport.admitIfNew(lookup,
                () -> InvocationEnqueueSupport.enqueueOrThrow(enqueuer::enqueue, metrics, executionRecord));
            
        // Return a response indicating that the invocation has been queued for processing.
        // This time, we return a new InvocationResponse with the status "queued" to indicate that the invocation has been accepted 
        // and is waiting to be processed. And not returning the replay response, because we have already checked that the execution 
        // is new and not a replay.
        return new InvocationResponse(executionRecord.executionId(), "queued", null, null);
    }

    public Optional<ExecutionStatus> getStatus(String executionId) {
        ExecutionRecord live = executionStore.getOrNull(executionId);
        if (live != null) {
            return Optional.of(responseMapper.toStatus(live));
        }
        // Finished: the mutable record is gone, the outcome is not.
        Outcome outcome = executionStore.outcomeOf(executionId);
        return outcome == null
                ? Optional.empty()
                : Optional.of(responseMapper.toStatus(executionId, outcome));
    }

    public void completeExecution(String executionId, InvocationResult result) {
        completionHandler.completeExecution(executionId, result);
    }

    public void completeExecution(String executionId, InvocationResult result, Integer completedAttempt) {
        completionHandler.completeExecution(executionId, result, completedAttempt);
    }

    /**
     * Under overload most arrivals are refused, and today each one first builds an
     * execution record, files it in the store and claims an idempotency key, only for
     * `abandonAdmission` to undo all three. At the peak of the comparison profile that
     * was 590 refusals a second against 299 dispatches, on a control plane the chart
     * caps at one CPU.
     *
     * <p>Skipped whenever a non-blank idempotency key is present: that request may be
     * a replay whose result is already stored, and a replay must be served however
     * full the queue is. The refusal is conservatively linearized at this pre-check;
     * new executions that pass the pre-check still reach `enqueue`, which remains
     * authoritative.
     */
    private void refuseEarlyIfQueueFull(String functionName, FunctionSpec spec, String idempotencyKey,
                                        InvocationKind kind) {
        if ((idempotencyKey != null && !idempotencyKey.isBlank())
                || !reactiveCoordinator.queueFullMeansRefusal(spec)
                || !enqueuer.isQueueFull(functionName)) {
            return;
        }
        metrics.queueRejected(functionName);
        metrics.refused(functionName, kind);
        throw new QueueFullException();
    }

}
