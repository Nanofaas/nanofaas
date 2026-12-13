package it.unimib.datai.nanofaas.controlplane.service;

import it.unimib.datai.nanofaas.controlplaneapi.service.InvocationEnqueuer;
import it.unimib.datai.nanofaas.controlplane.capacity.FunctionCapacityRegistry;
import it.unimib.datai.nanofaas.controlplane.capacity.InvocationCapacity;
import it.unimib.datai.nanofaas.controlplane.capacity.WaiterCapacity;
import it.unimib.datai.nanofaas.controlplane.execution.ExecutionStore;
import it.unimib.datai.nanofaas.controlplane.execution.IdempotencyStore;
import it.unimib.datai.nanofaas.controlplane.input.RetainedInputEstimator;
import it.unimib.datai.nanofaas.controlplane.registry.FunctionService;
import it.unimib.datai.nanofaas.controlplaneapi.service.AdmissionGateway;

final class TestWaiterCapacity {
    private TestWaiterCapacity() {
    }

    static Runtime runtime(ExecutionStore store, IdempotencyStore keys, Metrics metrics,
                           String... functionNames) {
        return runtime(store, keys, metrics, new FunctionCapacityRegistry(), functionNames);
    }

    /** On {@code generations}, the registry a test also admits its seeded records on. */
    static Runtime runtime(ExecutionStore store, IdempotencyStore keys, Metrics metrics,
                           FunctionCapacityRegistry generations, String... functionNames) {
        for (String functionName : functionNames) {
            generations.register(functionName, 1);
        }
        WaiterCapacity waiters = new WaiterCapacity(generations, 10_000, 1_000);
        InvocationCapacity capacity = new InvocationCapacity(
                generations, 10_000, 1_000, 64L << 20, 16L << 20, 64);
        InvocationExecutionFactory factory = ServiceFixtures.factory(
                store, keys, metrics, capacity,
                new RetainedInputEstimator.Limits(32, 16_384, 65_536, 64L << 20));
        return new Runtime(factory, waiters);
    }

    static InvocationService service(
            FunctionService functions,
            InvocationEnqueuer enqueuer,
            ExecutionStore store,
            IdempotencyStore keys,
            Metrics metrics,
            AdmissionGateway syncQueue,
            ExecutionCompletionHandler completion,
            String... functionNames) {
        return service(functions, enqueuer, store, keys, metrics, syncQueue, completion,
                new FunctionCapacityRegistry(), functionNames);
    }

    static InvocationService service(
            FunctionService functions,
            InvocationEnqueuer enqueuer,
            ExecutionStore store,
            IdempotencyStore keys,
            Metrics metrics,
            AdmissionGateway syncQueue,
            ExecutionCompletionHandler completion,
            FunctionCapacityRegistry generations,
            String... functionNames) {
        Runtime runtime = runtime(store, keys, metrics, generations, functionNames);
        InvocationResponseMapper responses = new InvocationResponseMapper();
        ReactiveInvocationCoordinator coordinator = new ReactiveInvocationCoordinator(
                enqueuer, metrics, syncQueue, null, completion, responses, runtime.waiters());
        return new InvocationService(
                functions, enqueuer, store, metrics, completion, runtime.factory(), responses, coordinator);
    }

    @SuppressWarnings("AvoidCommonTypeNames") // Test-local fixture intentionally mirrors the assembled runtime.
    record Runtime(InvocationExecutionFactory factory, WaiterCapacity waiters) { }
}
