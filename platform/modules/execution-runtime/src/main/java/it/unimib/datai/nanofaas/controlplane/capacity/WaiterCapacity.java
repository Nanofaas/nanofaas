package it.unimib.datai.nanofaas.controlplane.capacity;

import it.unimib.datai.nanofaas.controlplaneapi.capacity.InvocationQuotaExceededException;
import it.unimib.datai.nanofaas.executionruntimeapi.FunctionGeneration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Finite global and per-function admission authority for caller waiters.
 *
 * <p>One retained entry is published only after its quota reservation succeeds. The
 * returned handle is the sole detach capability and releases both the retained entry
 * and reservation exactly once. Closing this owner fences admission and drains every
 * published waiter, including shutdown races.
 *
 * <p>Waiters of different functions share no lock: a reservation only takes its function's
 * capacity lock and the quota's monitor. The fence is a volatile flag read on both sides of
 * the publication: a reservation that published after {@link #close} drained sees the flag
 * on its second read, and withdraws.
 */
public final class WaiterCapacity implements AutoCloseable {
    private final FunctionCapacityRegistry generations;
    private final ResourceQuota quota;
    private final AtomicLong nextId = new AtomicLong();
    private final Map<Long, Waiter> retained = new ConcurrentHashMap<>();
    private volatile boolean closed;

    public WaiterCapacity(FunctionCapacityRegistry generations, long globalLimit, long perFunctionLimit) {
        this.generations = Objects.requireNonNull(generations, "generations");
        quota = new ResourceQuota(
                generations, globalLimit, perFunctionLimit);
    }

    /** Reserves against the currently active generation, used for archived replay delivery. */
    public Waiter reserve(String functionName) {
        FunctionGeneration generation = generations.activeGeneration(functionName);
        if (generation == null) {
            throw quotaExceeded();
        }
        return reserve(generation);
    }

    /** Reserves and publishes one waiter, or fails without retaining any waiter state. */
    public Waiter reserve(FunctionGeneration generation) {
        Objects.requireNonNull(generation, "generation");
        if (closed) {
            throw quotaExceeded();
        }
        ResourceQuota.Reservation reservation = quota.tryReserve(generation, 1)
                .orElseThrow(WaiterCapacity::quotaExceeded);
        Waiter waiter = new Waiter(nextId.incrementAndGet(), reservation);
        retained.put(waiter.id, waiter);
        if (closed) {
            // A close that began meanwhile may have drained before this waiter was published.
            waiter.close();
            throw quotaExceeded();
        }
        return waiter;
    }

    public long reservedGlobally() {
        return quota.reservedGlobally();
    }

    public long reservedForFunction(String functionName) {
        return quota.reservedForFunction(functionName);
    }

    public long reservedForGeneration(FunctionGeneration generation) {
        return quota.reservedForGeneration(generation);
    }

    public int retainedWaiters() {
        return retained.size();
    }

    public ResourceQuota.Limits limits() {
        return quota.limits();
    }

    public void updateLimits(long globalLimit, long perFunctionLimit) {
        quota.updateLimits(globalLimit, perFunctionLimit);
    }

    @Override
    public void close() {
        closed = true;
        retained.values().forEach(Waiter::close);
    }

    private static InvocationQuotaExceededException quotaExceeded() {
        return new InvocationQuotaExceededException(InvocationQuotaExceededException.Resource.WAITER);
    }

    /** One attached caller's idempotent detach capability. */
    public final class Waiter implements AutoCloseable {
        private final long id;
        private final ResourceQuota.Reservation reservation;

        private Waiter(long id, ResourceQuota.Reservation reservation) {
            this.id = id;
            this.reservation = reservation;
        }

        /** The removal from the retained waiters is what makes the detach happen once. */
        @Override
        public void close() {
            if (retained.remove(id, this)) {
                reservation.close();
            }
        }
    }
}
