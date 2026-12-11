package it.unimib.datai.nanofaas.controlplane.deployment;

import it.unimib.datai.nanofaas.controlplaneapi.deployment.ManagedDeploymentTarget;
import it.unimib.datai.nanofaas.controlplaneapi.deployment.ReplicaObservation;
import it.unimib.datai.nanofaas.deploymentproviderapi.ReplicaStatus;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Shared, cached view of a managed deployment's replica status, so the autoscaler, the concurrency
 * governor and any other periodic consumer read the provider at most once per TTL window instead of
 * once per consumer per cycle.
 *
 * <p>Two paths, deliberately different in what they may cost the caller:</p>
 * <ul>
 *   <li>{@link #observe} is the <em>periodic</em> path and never blocks on the provider, not even on
 *       a cold start: it answers immediately with a {@link ReplicaObservation} — FRESH from cache,
 *       STALE (last-known-good, refresh scheduled) or UNAVAILABLE — and schedules the refresh in the
 *       background. One slow function can therefore never stall the loop's other functions, and a
 *       read error can never reach a consumer as {@code readyReplicas = 0} (invariant I9).</li>
 *   <li>{@link #refresh} is the <em>freshness-required</em> path for wake-up and lifecycle: it
 *       always reaches the provider and waits, but only up to
 *       {@link ReplicaRefreshLimits#freshnessDeadline()}. Past that the caller's thread is released with a
 *       {@link ReplicaStatusUnavailableException}, so a hung provider cannot occupy wake-up workers
 *       indefinitely (invariant I8).</li>
 * </ul>
 *
 * <p>Other semantics that keep the consumers safe:</p>
 * <ul>
 *   <li>At most one refresh per function/generation is outstanding (single-flight). Refreshes run on
 *       bounded executors with bounded queues: past the bound a submission is <em>rejected</em> and
 *       the refresh fails, which the stale-while-revalidate path already tolerates. Running the
 *       provider call on the caller's thread as a fallback ({@code CallerRunsPolicy}) is explicitly
 *       not an option — that is exactly the blocking this class exists to prevent.</li>
 *   <li>An expired entry whose refresh fails keeps its last-known-good value until
 *       {@link #DEFAULT_MAX_STALE}; past that the observation becomes UNAVAILABLE rather than an
 *       invented zero.</li>
 *   <li>{@link #invalidate} bumps the function's generation, cancels the owned task and drops the
 *       entry; a refresh already in flight for the previous generation is discarded instead of
 *       landing, so a stale response can never overwrite a newer target, answer for a
 *       re-registered function, or reinsert a removed entry.</li>
 * </ul>
 */
public final class ReplicaStatusSnapshot implements AutoCloseable, MeterBinder {

    private static final Logger log = LoggerFactory.getLogger(ReplicaStatusSnapshot.class);
    private static final String REPLICA_STATUS_FOR = "Replica status for ";

    /** Default freshness window: one autoscaler/governor poll interval. */
    public static final Duration DEFAULT_TTL = Duration.ofSeconds(5);

    /**
     * How far past the TTL a last-known-good value may still be served while refreshes keep
     * failing. Past it the unavailability is the answer.
     *
     * <p>Deliberately shorter than the autoscaler's progress window: a frozen value replayed for a
     * whole window is indistinguishable from a rollout making no progress, and would be reconciled
     * down as a stuck one. Bounding the age below that window means a dead read path can never
     * masquerade as a stuck rollout — it makes the scaler skip the cycle instead.
     */
    public static final Duration DEFAULT_MAX_STALE = Duration.ofSeconds(15);

    /** Which of the two refresh paths a task belongs to; also the only metric tag value set. */
    public enum RefreshPath {
        PERIODIC("periodic"),
        FRESHNESS("freshness");

        private final String tag;

        RefreshPath(String tag) {
            this.tag = tag;
        }

        public String tag() {
            return tag;
        }
    }

    /**
     * Raised when there is no replica reading to hand back: the freshness deadline elapsed, the
     * refresh was rejected by a saturated executor, or a newer generation superseded the fetch.
     * Extends {@link IllegalStateException} so existing callers that already treat a failed
     * forced-fresh read as an illegal state keep working unchanged.
     */
    public static final class ReplicaStatusUnavailableException extends IllegalStateException {
        public ReplicaStatusUnavailableException(String message) {
            super(message);
        }
    }

    private final ConcurrentMap<String, Entry> entries = new ConcurrentHashMap<>();
    private final AtomicLong generationSequence = new AtomicLong();
    private final InstantSource clock;
    private final Duration ttl;
    private final Duration maxStale;
    private final Duration freshnessDeadline;
    private final Executor periodicExecutor;
    private final Executor freshnessExecutor;
    private final List<ExecutorService> ownedExecutors;
    private final ReplicaSnapshotMeters meters = new ReplicaSnapshotMeters();

    /**
     * The refreshes run on the given executors, which stay their caller's: {@link #close()} leaves
     * them alone. The periodic and freshness paths may share one.
     */
    public ReplicaStatusSnapshot(InstantSource clock, Duration ttl, Executor periodicExecutor,
                                 Executor freshnessExecutor, Duration freshnessDeadline) {
        this(clock, ttl, periodicExecutor, freshnessExecutor, freshnessDeadline, List.of());
    }

    /**
     * Owns and bounds both refresh pools itself, and shuts them down in {@link #close()}.
     */
    public ReplicaStatusSnapshot(InstantSource clock, Duration ttl, ReplicaRefreshLimits limits) {
        this(clock, ttl, limits.periodicPool(), limits.freshnessPool(), limits.freshnessDeadline());
    }

    private ReplicaStatusSnapshot(InstantSource clock, Duration ttl, ThreadPoolExecutor periodicExecutor,
                                  ThreadPoolExecutor freshnessExecutor, Duration freshnessDeadline) {
        this(clock, ttl, periodicExecutor, freshnessExecutor, freshnessDeadline,
                List.of(periodicExecutor, freshnessExecutor));
    }

    private ReplicaStatusSnapshot(InstantSource clock, Duration ttl, Executor periodicExecutor,
                                  Executor freshnessExecutor, Duration freshnessDeadline,
                                  List<ExecutorService> ownedExecutors) {
        if (clock == null || periodicExecutor == null || freshnessExecutor == null) {
            throw new IllegalArgumentException("clock and refresh executors are required");
        }
        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("ttl must be positive");
        }
        if (freshnessDeadline == null || freshnessDeadline.isZero() || freshnessDeadline.isNegative()) {
            throw new IllegalArgumentException("freshnessDeadline must be positive");
        }
        this.clock = clock;
        this.ttl = ttl;
        this.maxStale = DEFAULT_MAX_STALE;
        this.freshnessDeadline = freshnessDeadline;
        this.periodicExecutor = periodicExecutor;
        this.freshnessExecutor = freshnessExecutor;
        this.ownedExecutors = ownedExecutors;
    }

    /**
     * Production defaults: system clock, {@link #DEFAULT_TTL} and {@link ReplicaRefreshLimits#DEFAULTS}
     * bounded daemon pools this snapshot owns and closes.
     */
    public static ReplicaStatusSnapshot withDefaults(InstantSource clock) {
        return new ReplicaStatusSnapshot(clock, DEFAULT_TTL, ReplicaRefreshLimits.DEFAULTS);
    }

    /**
     * Wiring for a control plane with no managed deployment provider: no refresh pool is created,
     * because no refresh could ever have a provider to call. Every refresh attempt is rejected, so
     * every observation is UNAVAILABLE — the honest answer to "there is no backend to read", and
     * the one invariant I9 already requires every consumer to handle. Owning no executor, this
     * snapshot has nothing to shut down, and {@link #close()} is a no-op beyond invalidation.
     */
    public static ReplicaStatusSnapshot withoutRefreshCapacity(InstantSource clock) {
        Executor noProvider = task -> {
            throw new RejectedExecutionException("no managed deployment provider is configured");
        };
        return new ReplicaStatusSnapshot(clock, DEFAULT_TTL, noProvider, noProvider,
                ReplicaRefreshLimits.DEFAULTS.freshnessDeadline());
    }

    /** Fetches a function's replica status from the deployment provider. */
    @FunctionalInterface
    public interface Fetcher {
        ReplicaStatus fetch(ManagedDeploymentTarget target);
    }

    /**
     * Non-blocking read for periodic consumers: answers from what is already known and schedules a
     * background refresh when the value is expired or missing. It never performs a synchronous
     * provider GET and never joins a refresh, so the caller's loop period is its own.
     *
     * <p>The first call for a function is therefore UNAVAILABLE rather than a blocking first fetch:
     * a periodic consumer skips one cycle and reads the value on the next one, which is strictly
     * better than holding the loop thread on a provider that may not answer.</p>
     */
    public ReplicaObservation observe(ManagedDeploymentTarget target, Fetcher fetcher) {
        Entry entry = entry(target);
        ReplicaObservation observation;
        Refresh refresh;
        synchronized (entry) {
            if (!target.backendId().equals(entry.backendId)) {
                resetFor(entry, target.backendId());
            }
            Instant now = clock.instant();
            ReplicaStatus status = entry.status;
            if (status != null && !isExpired(entry.fetchedAt, now)) {
                return ReplicaObservation.fresh(status, entry.fetchedAt);
            }
            if (status != null && !isTooStale(entry.fetchedAt, now)) {
                observation = ReplicaObservation.stale(status, entry.fetchedAt);
            } else {
                String reason = entry.failureReason;
                if (status != null) {
                    // Past the stale bound the cached value is no longer a defensible reading of
                    // reality. Drop it and report unavailability: a consumer that skips a cycle is
                    // more useful than one that acts on a confidently wrong replica count.
                    log.warn("Replica status for {} is older than the {} stale bound; dropping it",
                            target.functionName(), maxStale);
                    entry.status = null;
                    entry.fetchedAt = null;
                    if (reason == null) {
                        reason = "last reading was older than the " + maxStale + " stale bound";
                    }
                } else if (reason == null) {
                    reason = "no reading from the deployment provider yet";
                }
                observation = ReplicaObservation.unavailable(now, reason);
            }
            refresh = startOrJoinLocked(entry, target, fetcher, RefreshPath.PERIODIC);
        }
        // Submitted outside the entry lock: an inline executor would otherwise run the provider
        // call while holding it, blocking invalidate() and every other reader of this function.
        submitIfOwned(entry, refresh, target, RefreshPath.PERIODIC);
        return observation;
    }

    /**
     * Forced fresh read for wake-up and lifecycle paths: always reaches the provider (still
     * single-flight per function/generation), ignoring the cached value and its TTL, and waits at
     * most the configured freshness deadline.
     *
     * @throws ReplicaStatusUnavailableException if the deadline elapses, the refresh is rejected by
     *                                           a saturated executor, or a newer generation
     *                                           supersedes the fetch
     */
    public ReplicaStatus refresh(ManagedDeploymentTarget target, Fetcher fetcher) {
        Entry entry = entry(target);
        Refresh refresh;
        synchronized (entry) {
            if (!target.backendId().equals(entry.backendId)) {
                resetFor(entry, target.backendId());
            }
            refresh = startOrJoinLocked(entry, target, fetcher, RefreshPath.FRESHNESS);
        }
        submitIfOwned(entry, refresh, target, RefreshPath.FRESHNESS);
        return awaitWithinDeadline(entry, refresh, target);
    }

    /**
     * Invalidates the cached value after a target change, a removal or a re-registration.
     *
     * <p>Order matters: the entry is detached from the map first so no new reader can attach to a
     * doomed generation, then — under the entry lock — the generation is bumped, the owned task is
     * cancelled and any caller waiting on it is released. A refresh that completes afterwards finds
     * a superseded generation on a detached entry: it can neither publish its value nor reinsert
     * the entry into the map.</p>
     */
    public void invalidate(String functionName) {
        Entry entry = entries.remove(functionName);
        if (entry == null) {
            return;
        }
        FutureTask<Void> task;
        CompletableFuture<ReplicaStatus> pending;
        synchronized (entry) {
            entry.generation = nextGeneration();
            entry.backendId = null;
            entry.status = null;
            entry.fetchedAt = null;
            entry.failureReason = null;
            task = entry.task;
            entry.task = null;
            pending = entry.inFlight;
            entry.inFlight = null;
        }
        if (pending != null) {
            // Release any waiter before cancelling, so a task cancelled before it ever ran cannot
            // leave a caller waiting for a completion that will never come.
            pending.completeExceptionally(new ReplicaStatusUnavailableException(
                    REPLICA_STATUS_FOR + functionName + " was invalidated while it was being fetched"));
        }
        if (task != null) {
            // Cancellation is best effort and is all the Fetcher contract supports: a queued task is
            // really dropped, a running one is interrupted, and a provider adapter that ignores
            // interrupts simply finishes into the generation guard.
            task.cancel(true);
        }
    }

    /**
     * Stops the executors owned by this snapshot and retires every entry. Injected executors belong
     * to their caller and are deliberately left alone. Detached in-flight provider calls may finish,
     * but their generation guard prevents them from publishing state after shutdown.
     */
    @Override
    public void close() {
        entries.forEach((name, entry) -> invalidate(name));
        for (ExecutorService executor : ownedExecutors) {
            // shutdownNow drains the queue without ever running what it discards, so those tasks
            // never get to account for their own dequeue: release their slots here instead.
            for (Runnable drained : executor.shutdownNow()) {
                if (drained instanceof RefreshTask task) {
                    task.releaseQueueSlot();
                }
            }
        }
    }

    /** Whether every executor this snapshot owns has terminated (nothing to check when injected). */
    public boolean isTerminated() {
        return ownedExecutors.stream().allMatch(ExecutorService::isTerminated);
    }

    // ---------------------------------------------------------------- observability

    /** Functions currently held in the snapshot. */
    int entryCount() {
        return entries.size();
    }

    /** Age of the oldest cached reading, or {@link Duration#ZERO} when nothing is cached. */
    Duration maxObservationAge() {
        Instant now = clock.instant();
        Duration oldest = Duration.ZERO;
        for (Entry entry : entries.values()) {
            Instant fetchedAt = entry.fetchedAt;
            if (fetchedAt != null) {
                Duration age = Duration.between(fetchedAt, now);
                if (age.compareTo(oldest) > 0) {
                    oldest = age;
                }
            }
        }
        return oldest.isNegative() ? Duration.ZERO : oldest;
    }

    /** See {@link ReplicaSnapshotMeters}. */
    @Override
    public void bindTo(MeterRegistry registry) {
        meters.bindTo(registry, this);
    }

    // ---------------------------------------------------------------- internals

    private Entry entry(ManagedDeploymentTarget target) {
        return entries.computeIfAbsent(target.functionName(), name -> new Entry(nextGeneration()));
    }

    private long nextGeneration() {
        return generationSequence.incrementAndGet();
    }

    private ReplicaSnapshotMeters.PathStats stats(RefreshPath path) {
        return meters.of(path);
    }

    private Executor executor(RefreshPath path) {
        return path == RefreshPath.PERIODIC ? periodicExecutor : freshnessExecutor;
    }

    private void resetFor(Entry entry, String backendId) {
        entry.generation = nextGeneration();
        entry.backendId = backendId;
        entry.status = null;
        entry.fetchedAt = null;
        entry.failureReason = null;
        entry.inFlight = null;
        entry.task = null;
    }

    /**
     * Single-flight: returns the refresh already in flight for this function/generation, or a new
     * one whose task the caller must submit outside the entry lock.
     *
     * <p>A freshness read does not join a periodic refresh still waiting in the periodic queue: that
     * is the queue its own pool exists to keep it out of. It takes the refresh over instead, on its
     * own pool; nobody waits on a periodic refresh's future, so the swap is invisible to observers. A
     * periodic refresh already reading the provider is joined, since it is the fresher answer.</p>
     */
    private Refresh startOrJoinLocked(Entry entry, ManagedDeploymentTarget target,
                                      Fetcher fetcher, RefreshPath path) {
        if (entry.inFlight != null && !entry.inFlight.isDone()) {
            boolean takeOver = path == RefreshPath.FRESHNESS && entry.task != null && entry.task.queuedPeriodic();
            if (!takeOver) {
                return new Refresh(entry.inFlight, null);
            }
            entry.task.cancel(false);
            entry.inFlight.completeExceptionally(new ReplicaStatusUnavailableException(
                    REPLICA_STATUS_FOR + target.functionName() + " was taken over by a freshness read"));
        }
        long capturedGeneration = entry.generation;
        CompletableFuture<ReplicaStatus> result = new CompletableFuture<>();
        RefreshTask task = new RefreshTask(path, stats(path),
                () -> fetchAndApply(entry, target, capturedGeneration, result, fetcher, path));
        entry.inFlight = result;
        entry.task = task;
        return new Refresh(result, task);
    }

    private void submitIfOwned(Entry entry, Refresh refresh, ManagedDeploymentTarget target, RefreshPath path) {
        if (refresh.task() == null) {
            return;
        }
        ReplicaSnapshotMeters.PathStats stats = stats(path);
        stats.queued.incrementAndGet();
        try {
            executor(path).execute(refresh.task());
        } catch (RuntimeException rejected) {
            refresh.task().releaseQueueSlot();
            stats.rejected.incrementAndGet();
            log.warn("Replica status refresh for {} rejected by the {} refresh executor: {}",
                    target.functionName(), path.tag(), rejected.toString());
            forget(entry, refresh);
            // Completing exceptionally is what keeps single-flight honest under a saturated queue:
            // the shared future is done, so the next cycle may try again instead of waiting forever
            // on a task nobody will ever run.
            refresh.result().completeExceptionally(new ReplicaStatusUnavailableException(
                    "Replica status refresh for " + target.functionName()
                            + " was rejected by the " + path.tag() + " refresh executor"));
        }
    }

    /** Waits for a forced-fresh result, releasing the caller's thread once the deadline elapses. */
    private ReplicaStatus awaitWithinDeadline(Entry entry, Refresh refresh, ManagedDeploymentTarget target) {
        try {
            return refresh.result().get(freshnessDeadline.toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException _) {
            ReplicaStatusUnavailableException failure = new ReplicaStatusUnavailableException(
                    REPLICA_STATUS_FOR + target.functionName() + " was not available within the "
                            + freshnessDeadline + " freshness deadline");
            if (refresh.result().completeExceptionally(failure)) {
                // Nobody can still be served by this fetch: every waiter shares the future that has
                // just failed, so cancelling is free of collateral damage and frees a pool slot.
                cancel(entry, refresh);
            }
            throw failure;
        } catch (ExecutionException failure) {
            throw rethrow(failure.getCause());
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            throw new ReplicaStatusUnavailableException(
                    "Interrupted while reading the replica status of " + target.functionName());
        }
    }

    private static RuntimeException rethrow(Throwable cause) {
        if (cause instanceof RuntimeException runtime) {
            return runtime;
        }
        if (cause instanceof Error error) {
            throw error;
        }
        return new IllegalStateException(cause);
    }

    private void cancel(Entry entry, Refresh refresh) {
        forget(entry, refresh);
        if (refresh.task() != null) {
            refresh.task().cancel(true);
        }
    }

    /** Detaches this refresh from the entry, but only while the entry still owns it. */
    @SuppressWarnings("ReferenceEquality") // Identity is the ownership token for an in-flight refresh.
    private void forget(Entry entry, Refresh refresh) {
        synchronized (entry) { // NOSONAR (java:S2445): this object is its own monitor by design; every path locks the same instance
            if (entry.inFlight == refresh.result()) {
                entry.inFlight = null;
            }
            if (entry.task == refresh.task()) {
                entry.task = null;
            }
        }
    }

    private void fetchAndApply(Entry entry, ManagedDeploymentTarget target, long capturedGeneration,
                               CompletableFuture<ReplicaStatus> result, Fetcher fetcher, RefreshPath path) {
        ReplicaSnapshotMeters.PathStats stats = stats(path);
        stats.active.incrementAndGet();
        long startedAt = System.nanoTime();
        try {
            ReplicaStatus status;
            try {
                status = fetcher.fetch(target);
            } catch (Throwable failure) { // NOSONAR (java:S1181): owned resources must be released or failed on an Error too
                // Nobody subscribes to this future on the stale-while-revalidate path, so without a
                // log a provider that has been failing for hours leaves no trace anywhere.
                log.warn("Replica status refresh failed for {}", target.functionName(), failure);
                stats.failed.incrementAndGet();
                recordFailure(entry, capturedGeneration, target, summarise(failure));
                result.completeExceptionally(failure);
                return;
            }
            boolean applied;
            synchronized (entry) { // NOSONAR (java:S2445): this object is its own monitor by design; every path locks the same instance
                applied = entry.generation == capturedGeneration && target.backendId().equals(entry.backendId);
                if (applied) {
                    // A late completion still lands here: it is a real reading for the generation
                    // that asked for it, even if its caller has already given up on the deadline.
                    entry.status = status;
                    entry.fetchedAt = clock.instant();
                    entry.failureReason = null;
                }
                // Otherwise a newer generation (removal, re-registration or target change) owns this
                // entry now: the stale in-flight refresh must not overwrite it.
            }
            if (!applied) {
                // The guard protected the cache, but a caller blocked on this future would still have
                // been handed the old incarnation's replica count. A forced-fresh read that spans a
                // deprovision and re-registration must fail rather than answer for a function that no
                // longer exists in that form; the caller's next read starts from the new generation.
                result.completeExceptionally(new ReplicaStatusUnavailableException(
                        REPLICA_STATUS_FOR + target.functionName()
                                + " was superseded by a newer generation while it was being fetched"));
                return;
            }
            result.complete(status);
        } finally {
            stats.active.decrementAndGet();
            stats.completed.incrementAndGet();
            stats.durationNanos.addAndGet(System.nanoTime() - startedAt);
        }
    }

    private void recordFailure(Entry entry, long capturedGeneration, ManagedDeploymentTarget target, String reason) {
        synchronized (entry) { // NOSONAR (java:S2445): this object is its own monitor by design; every path locks the same instance
            if (entry.generation == capturedGeneration && target.backendId().equals(entry.backendId)) {
                entry.failureReason = reason;
            }
        }
    }

    private static String summarise(Throwable failure) {
        String message = failure.getMessage();
        String type = failure.getClass().getSimpleName();
        return message == null || message.isBlank() ? type : type + ": " + message;
    }

    private boolean isExpired(Instant fetchedAt, Instant now) {
        return !now.isBefore(fetchedAt.plus(ttl));
    }

    private boolean isTooStale(Instant fetchedAt, Instant now) {
        return !now.isBefore(fetchedAt.plus(ttl).plus(maxStale));
    }

    /** The shared result of one refresh, plus the task to submit when this caller started it. */
    private record Refresh(CompletableFuture<ReplicaStatus> result, RefreshTask task) {
    }

    /**
     * A refresh task that releases its own queue slot. {@link java.util.concurrent.ThreadPoolExecutor}
     * calls {@code run()} on every task it dequeues, cancelled ones included (where {@code run()}
     * returns without executing the body), so accounting for the dequeue here keeps the depth gauge
     * accurate whether the task ran, was cancelled while queued, or was interrupted mid-flight.
     */
    private static final class RefreshTask extends FutureTask<Void> {
        private final RefreshPath path;
        private final ReplicaSnapshotMeters.PathStats stats;
        private final AtomicBoolean dequeued = new AtomicBoolean();

        private RefreshTask(RefreshPath path, ReplicaSnapshotMeters.PathStats stats, Runnable body) {
            super(body, null);
            this.path = path;
            this.stats = stats;
        }

        /** A periodic refresh its executor has not dequeued yet. */
        private boolean queuedPeriodic() {
            return path == RefreshPath.PERIODIC && !dequeued.get();
        }

        @Override
        public void run() {
            releaseQueueSlot();
            super.run();
        }

        private void releaseQueueSlot() {
            if (dequeued.compareAndSet(false, true)) {
                stats.queued.decrementAndGet();
            }
        }
    }

    private static final class Entry {
        volatile long generation;
        volatile String backendId;
        volatile ReplicaStatus status; // NOSONAR (java:S3077): thread-safe or immutable value replaced wholesale
        volatile Instant fetchedAt;
        volatile CompletableFuture<ReplicaStatus> inFlight; // NOSONAR (java:S3077): thread-safe or immutable value replaced wholesale
        volatile RefreshTask task; // NOSONAR (java:S3077): thread-safe or immutable value replaced wholesale
        /** Short summary of the last failed fetch; a string, so no stack trace is retained. */
        volatile String failureReason;

        Entry(long generation) {
            this.generation = generation;
        }
    }
}
