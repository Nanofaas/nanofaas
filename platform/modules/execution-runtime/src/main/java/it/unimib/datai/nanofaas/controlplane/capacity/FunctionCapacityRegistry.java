package it.unimib.datai.nanofaas.controlplane.capacity;

import it.unimib.datai.nanofaas.controlplaneapi.capacity.DispatchCapacity;
import it.unimib.datai.nanofaas.executionruntimeapi.DispatchOwnership;
import it.unimib.datai.nanofaas.executionruntimeapi.FunctionGeneration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The single, core-owned capacity authority: what limits a function's in-flight
 * work, independently of any optional queue or governor module.
 *
 * <p>Each registration is a {@link FunctionGeneration}, minted here: this is the
 * core's generation authority, and {@link #activeGeneration(String)} is where the
 * other per-function resource owners read the identity they attribute their own
 * state to. Removing a function retires its current generation (no further
 * acquisition) while its already-acquired slots keep draining under the old
 * identity; re-registering the same name creates a new generation, so an old
 * lease can never decrement the new registration's state (ADR 0001 §7 / invariant
 * I7). A {@link DispatchLease} carries its generation, so completion paths release
 * exactly the capacity the attempt acquired (invariant I4) rather than releasing by
 * name alone.
 *
 * <p>Only ownership handles release slots; observations never grant release authority.
 */
public final class FunctionCapacityRegistry implements DispatchCapacity {
    private static final Logger log = LoggerFactory.getLogger(FunctionCapacityRegistry.class);

    /**
     * Process-wide, not per registry: a generation is compared by value, so one minted by another
     * registry must never equal one of this registry's, or a fence comparing them would hold by
     * coincidence of numbering.
     */
    private static final AtomicLong NEXT_GENERATION = new AtomicLong(1);
    private final ConcurrentHashMap<String, Entry> entries = new ConcurrentHashMap<>();
    private final Set<Consumer<String>> capacityListeners = ConcurrentHashMap.newKeySet();

    /**
     * Registers a listener invoked (after the registry lock is released) when a function
     * transitions to having at least one free dispatch slot: a raised effective or configured
     * concurrency (re-registration included), a lifted pause, or the release of a name-based
     * (direct-dispatch) lease. Releases of generation leases report through their own
     * {@code onReleased} callback instead. Optional: a registry with no listeners behaves
     * exactly as before.
     */
    public void addCapacityListener(Consumer<String> listener) {
        capacityListeners.add(listener);
    }

    /**
     * Registers (or re-registers) a function's configured concurrency and returns the
     * active generation's state. Re-registering while a previous generation still drains
     * retires that generation and creates a new one.
     */
    public FunctionCapacityState register(String functionName, int configuredConcurrency) {
        return register(functionName, configuredConcurrency, true);
    }

    private FunctionCapacityState register(String functionName, int configuredConcurrency, boolean lifecycleOwned) {
        Entry entry = entries.computeIfAbsent(functionName, ignored -> new Entry());
        FunctionCapacityState registered;
        boolean opened = false;
        entry.lock.lock();
        try {
            if (entries.get(functionName) != entry) {
                registered = null; // Replaced meanwhile: retried below, outside this entry's lock.
            } else {
                entry.lifecycleOwned |= lifecycleOwned;
                FunctionCapacityState current = entry.state;
                if (current == null || !current.isActive()) {
                    if (current != null && current.inFlight() > 0) {
                        // Retire the old generation: it keeps its slots and drains on release.
                        entry.draining.put(entry.generation, current);
                    }
                    FunctionGeneration newGeneration =
                            new FunctionGeneration(functionName, NEXT_GENERATION.getAndIncrement());
                    registered = new FunctionCapacityState(newGeneration, configuredConcurrency,
                            () -> onStateDrained(functionName, entry, newGeneration));
                    entry.state = registered;
                    entry.generation = newGeneration;
                    entry.published = registered;
                } else {
                    // An update (FunctionService replays registration) may raise a full generation.
                    boolean wasDispatchable = current.canDispatch();
                    // A standalone call that found no entry, delayed past a lifecycle registration,
                    // must not replace the configuration that registration owns (#289).
                    if (lifecycleOwned || !entry.lifecycleOwned) current.concurrency(configuredConcurrency);
                    opened = !wasDispatchable && current.canDispatch();
                    registered = current;
                }
            }
        } finally {
            entry.lock.unlock();
        }
        if (registered == null) {
            return register(functionName, configuredConcurrency, lifecycleOwned);
        }
        // Fire outside the entry lock: listeners may take other locks.
        if (opened) notifyCapacityAvailable(functionName);
        return registered;
    }

    /**
     * Retires the current generation. The entry stays while any slot is held (active or a
     * draining generation) and disappears once everything drains.
     */
    public void remove(String functionName) {
        for (; ; ) {
            Entry entry = entries.get(functionName);
            if (entry == null) {
                return;
            }
            entry.lock.lock();
            try {
                if (entries.get(functionName) != entry) {
                    continue;
                }
                FunctionCapacityState state = entry.state;
                if (state == null) {
                    entries.remove(functionName, entry);
                } else {
                    entry.published = null;
                    state.deactivate();
                    if (fullyDrained(entry)) {
                        entries.remove(functionName, entry);
                    }
                }
                return;
            } finally {
                entry.lock.unlock();
            }
        }
    }

    /**
     * The active generation's state, or {@code null} when absent or retired. A read of the state
     * the entry published, without its lock: admissions and releases of the same function hold
     * that lock, and the scheduler makes this read inside its own gate on every selection.
     */
    public FunctionCapacityState state(String functionName) {
        Entry entry = entries.get(functionName);
        FunctionCapacityState published = entry == null ? null : entry.published;
        return published != null && published.isActive() ? published : null;
    }

    @Override
    public DispatchOwnership tryAcquireLease(FunctionGeneration generation,
                                               Runnable onReleased) {
        if (generation == null) return null;
        return withActiveGeneration(generation, () -> {
            Entry entry = entries.get(generation.functionName());
            FunctionCapacityState current = entry.state;
            if (!current.tryAcquireSlot()) return null;
            return new DispatchLease(generation, () -> {
                releaseSlot(generation);
                onReleased.run();
            });
        });
    }

    /**
     * The identity of the name's active incarnation, or {@code null} when the name has
     * no registration (or only retired ones still draining).
     *
     * <p>This is the read other per-function resource owners use to fence a stale event:
     * an event carrying an older {@link FunctionGeneration} may close what that
     * generation owned, but must neither recreate an entry nor mutate the current one
     * (ADR 0001 §8.2, invariant I7).
     *
     * <p>Like {@link #state}, a read without the entry lock. It can be stale the moment it
     * returns, as it always could: whatever acquires on a generation re-checks it under the lock,
     * through {@link #withActiveGeneration}.
     */
    public FunctionGeneration activeGeneration(String functionName) {
        FunctionCapacityState active = state(functionName);
        return active == null ? null : active.generation();
    }

    /**
     * Runs an accounting acquisition only while {@code expectedGeneration} is the
     * exact active incarnation. Holding the entry lock across the callback makes the
     * lifecycle check atomic with the acquisition: remove/re-register linearizes
     * entirely before or after it.
     *
     * <p>Package-private because this is an authority hook for sibling ownership
     * primitives, not another public lifecycle API. Returns {@code null} when the
     * generation is absent, retired, or superseded.
     */
    <T> T withActiveGeneration(FunctionGeneration expectedGeneration, Supplier<T> acquisition) {
        Entry entry = entries.get(expectedGeneration.functionName());
        if (entry == null) {
            return null;
        }
        entry.lock.lock();
        try {
            FunctionCapacityState state = activeState(expectedGeneration.functionName(), entry);
            if (state == null || !expectedGeneration.equals(entry.generation)) {
                return null;
            }
            return acquisition.get();
        } finally {
            entry.lock.unlock();
        }
    }

    /**
     * Excludes new dispatch leases while an idle generation changes its deployment.
     * Provider I/O runs outside capacity locks, so other functions and the scheduler
     * remain live. The captured state is resumed even on failure or replacement.
     */
    public boolean runIfIdle(FunctionGeneration generation, BooleanSupplier operation) {
        FunctionCapacityState paused = withActiveGeneration(generation, () -> {
            FunctionCapacityState state = entries.get(generation.functionName()).state;
            return state.tryPauseDispatchIfIdle() ? state : null;
        });
        if (paused == null) return false;
        try {
            return operation.getAsBoolean();
        } finally {
            paused.resumeDispatch();
            if (state(generation.functionName()) == paused && paused.canDispatch()) {
                notifyCapacityAvailable(generation.functionName());
            }
        }
    }

    /**
     * Attempt-scoped acquisition used by the core dispatch path. Auto-registers the
     * function for standalone callers on first use. In production the core registration
     * listener owns configuration, so an old task cannot override an update or governor.
     * Acquires against the active generation and returns the
     * lease the attempt owns, or {@code null} when the function is at capacity.
     */
    public DispatchLease tryAcquireLease(String functionName, int configuredConcurrency) {
        Entry entry = entries.get(functionName);
        if (entry == null) {
            register(functionName, configuredConcurrency, false);
            entry = entries.get(functionName);
            if (entry == null) {
                return null;
            }
        }
        entry.lock.lock();
        try {
            FunctionCapacityState state = activeState(functionName, entry);
            if (state == null) return null;
            if (!entry.lifecycleOwned) state.concurrency(configuredConcurrency);
            if (!state.tryAcquireSlot()) return null;
            FunctionGeneration generation = entry.generation;
            return new DispatchLease(generation, () -> releaseDirectSlot(generation));
        } finally {
            entry.lock.unlock();
        }
    }

    public int configuredConcurrency(String functionName) {
        FunctionCapacityState state = state(functionName);
        return state == null ? 0 : state.configuredConcurrency();
    }

    public int effectiveConcurrency(String functionName) {
        FunctionCapacityState state = state(functionName);
        return state == null ? 0 : state.effectiveConcurrency();
    }

    /**
     * In-flight count of the active generation, matching the pre-move contract: a retired
     * generation's still-draining slots are internal drain bookkeeping, not reported work.
     */
    public int inFlight(String functionName) {
        FunctionCapacityState state = state(functionName);
        return state == null ? 0 : state.inFlight();
    }

    /** Number of inactive generations still retained while their slots drain. */
    public int retiredGenerationCount() {
        int retired = 0;
        for (Map.Entry<String, Entry> mapped : entries.entrySet()) {
            String functionName = mapped.getKey();
            Entry entry = mapped.getValue();
            entry.lock.lock();
            try {
                if (entries.get(functionName) != entry) {
                    continue;
                }
                if (entry.state != null && !entry.state.isActive()) {
                    retired++;
                }
                retired += entry.draining.size();
            } finally {
                entry.lock.unlock();
            }
        }
        return retired;
    }

    public void setEffectiveConcurrency(String functionName, int concurrency) {
        Entry entry = entries.get(functionName);
        if (entry == null) {
            return;
        }
        boolean opened;
        entry.lock.lock();
        try {
            FunctionCapacityState state = activeState(functionName, entry);
            if (state == null) {
                return;
            }
            boolean wasDispatchable = state.canDispatch();
            state.setEffectiveConcurrency(concurrency);
            opened = !wasDispatchable && state.canDispatch();
        } finally {
            entry.lock.unlock();
        }
        // Fire outside the entry lock: listeners may take other locks.
        if (opened) notifyCapacityAvailable(functionName);
    }

    /** Replica lifecycle fence, independent of governor limits and temporary idle-operation pauses. */
    public boolean setReplicaDispatchPaused(FunctionGeneration generation, boolean paused) {
        Boolean opened = withActiveGeneration(generation, () -> {
            FunctionCapacityState state = entries.get(generation.functionName()).state;
            boolean wasDispatchable = state.canDispatch();
            state.setReplicaDispatchPaused(paused);
            return !wasDispatchable && state.canDispatch();
        });
        if (opened == null) return false;
        if (opened) notifyCapacityAvailable(generation.functionName());
        return true;
    }

    private void notifyCapacityAvailable(String functionName) {
        for (Consumer<String> listener : capacityListeners) {
            try {
                listener.accept(functionName);
            } catch (RuntimeException ex) {
                log.warn("Capacity listener failed for function {}", functionName, ex);
            }
        }
    }

    int entryCount() {
        return entries.size();
    }

    private FunctionCapacityState activeState(String functionName, Entry entry) {
        return entries.get(functionName) == entry && entry.state != null && entry.state.isActive()
                ? entry.state
                : null;
    }

    /** Release for a lease carrying its generation: never crosses into another generation. */
    private void releaseSlot(FunctionGeneration generation) {
        Entry entry = entries.get(generation.functionName());
        if (entry == null) return;
        entry.lock.lock();
        try {
            FunctionCapacityState acquired = generation.equals(entry.generation)
                    ? entry.state : entry.draining.get(generation);
            if (acquired == null) return;
            acquired.releaseSlot();
        } finally {
            entry.lock.unlock();
        }
    }

    /**
     * Release for the name-based (direct-dispatch) lease, which has no release callback of its
     * own: when the release reopens the full active generation, listeners hear it after the entry
     * lock, as for any other opening. With no listener registered (no engine) it is exactly
     * {@link #releaseSlot}.
     */
    private void releaseDirectSlot(FunctionGeneration generation) {
        if (capacityListeners.isEmpty()) {
            releaseSlot(generation);
            return;
        }
        Entry entry = entries.get(generation.functionName());
        if (entry == null) return;
        boolean opened;
        entry.lock.lock();
        try {
            FunctionCapacityState acquired = generation.equals(entry.generation)
                    ? entry.state : entry.draining.get(generation);
            if (acquired == null) return;
            boolean wasDispatchable = acquired.canDispatch();
            acquired.releaseSlot();
            // A retired generation's slot is no capacity the active one can use.
            opened = acquired == entry.state && !wasDispatchable && acquired.canDispatch();
        } finally {
            entry.lock.unlock();
        }
        if (opened) notifyCapacityAvailable(generation.functionName());
    }

    /**
     * Called (through a state's drain callback) when a generation becomes inactive with no
     * in-flight work left: a retired current generation drops the whole entry, a draining old
     * generation drops just itself. Runs under the entry lock (reentrant).
     */
    private void onStateDrained(String functionName, Entry entry, FunctionGeneration generation) {
        entry.lock.lock();
        try {
            if (entries.get(functionName) != entry) {
                return;
            }
            if (generation.equals(entry.generation)) {
                if (fullyDrained(entry)) {
                    entries.remove(functionName, entry);
                }
            } else {
                entry.draining.remove(generation);
                // The last generation to drain may be an old one (#288): once the current one is
                // retired too, nothing is left to keep the entry. An active replacement stays.
                if (entry.state != null && !entry.state.isActive() && fullyDrained(entry)) {
                    entries.remove(functionName, entry);
                }
            }
        } finally {
            entry.lock.unlock();
        }
    }

    private boolean fullyDrained(Entry entry) {
        if (entry.state != null && entry.state.inFlight() > 0) {
            return false;
        }
        for (FunctionCapacityState draining : entry.draining.values()) {
            if (draining.inFlight() > 0) {
                return false;
            }
        }
        return true;
    }

    private static final class Entry {
        private final ReentrantLock lock = new ReentrantLock();
        private FunctionCapacityState state;
        private FunctionGeneration generation;
        /**
         * The active state, for the reads that take no lock: set with a new generation and
         * cleared before its retirement, both under {@link #lock}. An entry leaves the map only
         * once its state is retired, so a published state always belongs to the mapped entry.
         */
        private volatile FunctionCapacityState published;
        private boolean lifecycleOwned;
        private final Map<FunctionGeneration, FunctionCapacityState> draining = new LinkedHashMap<>();
    }
}
