package it.unimib.datai.nanofaas.controlplane.registry;

import it.unimib.datai.nanofaas.controlplaneapi.registry.ReplicaControlLease;
import it.unimib.datai.nanofaas.controlplane.capacity.FunctionCapacityRegistry;
import it.unimib.datai.nanofaas.executionruntimeapi.FunctionGeneration;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Who holds exclusive replica control of each function, and until when. It only keeps the book:
 * every caller holds the function's operation lock.
 *
 * <p>A lease belongs to one generation, and is dropped the first time it is looked up after the
 * function was removed or re-registered. Expiry fences writes, never the drain: an expired lease
 * still owns the function until it is drained and released, or recovered.</p>
 */
final class ReplicaLeases {
    private static final Duration MAX_TTL = Duration.ofDays(1);

    private final FunctionCapacityRegistry generations;
    private final LongSupplier nanoTime;
    private final Map<String, ReplicaControlLease> owners = new ConcurrentHashMap<>();

    ReplicaLeases(FunctionCapacityRegistry generations, LongSupplier nanoTime) {
        this.generations = generations;
        this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime");
    }

    /** The lease owning {@code function}'s active generation, expired or not. */
    ReplicaControlLease ownerOf(String function) {
        ReplicaControlLease lease = owners.get(function);
        if (lease != null && !lease.generation().equals(generations.activeGeneration(function))) {
            owners.remove(function, lease);
            return null;
        }
        return lease;
    }

    /** Whether {@code lease} owns its function and has not expired: what a write requires. */
    boolean writes(ReplicaControlLease lease) {
        return lease.equals(ownerOf(lease.generation().functionName())) && !expired(lease.deadlineNanos());
    }

    /** Whether {@code lease} is the one on the book, even for a generation that is gone. */
    boolean isRecorded(ReplicaControlLease lease) {
        return lease.equals(owners.get(lease.generation().functionName()));
    }

    long deadline(Duration ttl) {
        if (ttl == null || ttl.isZero() || ttl.isNegative() || ttl.compareTo(MAX_TTL) > 0) {
            throw new IllegalArgumentException("positive lease TTL up to one day required");
        }
        return nanoTime.getAsLong() + ttl.toNanos();
    }

    boolean expired(long deadlineNanos) {
        return nanoTime.getAsLong() >= deadlineNanos;
    }

    /** Records a lease with a fresh token, replacing whatever the function had. */
    ReplicaControlLease grant(FunctionGeneration generation, String owner, long deadlineNanos) {
        ReplicaControlLease lease = new ReplicaControlLease(generation, UUID.randomUUID().toString(), owner, deadlineNanos);
        owners.put(generation.functionName(), lease);
        return lease;
    }

    void release(ReplicaControlLease lease) {
        owners.remove(lease.generation().functionName(), lease);
    }
}
