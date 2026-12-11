package it.unimib.datai.nanofaas.controlplane.capacity;

import it.unimib.datai.nanofaas.executionruntimeapi.DispatchOwnership;
import it.unimib.datai.nanofaas.executionruntimeapi.FunctionGeneration;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FunctionCapacityRegistryTest {
    /**
     * A generation is an identity only within its authority: one minted by another registry must
     * never pass for it, or a fence comparing the two would hold by coincidence of numbering.
     */
    @Test
    void twoRegistriesNeverMintEqualGenerations() {
        FunctionCapacityRegistry one = new FunctionCapacityRegistry();
        FunctionCapacityRegistry other = new FunctionCapacityRegistry();
        one.register("fn", 1);
        other.register("fn", 1);

        assertThat(one.activeGeneration("fn")).isNotEqualTo(other.activeGeneration("fn"));
    }

    @Test
    void idleOperationPausesBothAcquisitionPathsWithoutHoldingCapacityLocks() throws Exception {
        var registry = new FunctionCapacityRegistry();
        var state = registry.register("echo", 2);
        var other = registry.register("other", 1);
        var entered = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        var notifications = new AtomicInteger();
        registry.addCapacityListener(_ -> notifications.incrementAndGet());
        try (var executor = Executors.newFixedThreadPool(2)) {
            var mutation = executor.submit(() -> registry.runIfIdle(state.generation(), () -> {
                entered.countDown();
                try {
                    if (!finish.await(5, TimeUnit.SECONDS)) throw new AssertionError("release mutation");
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
                return true;
            }));
            try {
                assertThat(entered.await(1, TimeUnit.SECONDS)).isTrue();
                executor.submit(() -> {
                    assertThat(state.canDispatch()).isFalse();
                    assertThat(registry.tryAcquireLease(state.generation(), () -> { })).isNull();
                    assertThat(registry.tryAcquireLease("echo", 2)).isNull();
                    assertThat(registry.runIfIdle(state.generation(), () -> {
                        throw new AssertionError("overlapping idle operation");
                    })).isFalse();
                    var lease = registry.tryAcquireLease(other.generation(), () -> { });
                    assertThat(lease).isNotNull();
                    lease.release();
                    registry.setEffectiveConcurrency("echo", 1);
                }).get(1, TimeUnit.SECONDS);
            } finally {
                finish.countDown();
            }
            assertThat(mutation.get(1, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(notifications).hasValue(1);
        assertThat(registry.effectiveConcurrency("echo")).isEqualTo(1);
        var resumed = registry.tryAcquireLease(state.generation(), () -> { });
        assertThat(resumed).isNotNull();
        assertThat(registry.tryAcquireLease(state.generation(), () -> { })).isNull();
        resumed.release();
    }

    @Test
    void acquiredDispatchPreventsIdleOperation() {
        var registry = new FunctionCapacityRegistry();
        var generation = registry.register("echo", 1).generation();
        var lease = registry.tryAcquireLease(generation, () -> { });
        try {
            assertThat(registry.runIfIdle(generation, () -> {
                throw new AssertionError("must not remove a busy replica");
            })).isFalse();
        } finally {
            lease.release();
        }
        assertThat(registry.runIfIdle(generation, () -> true)).isTrue();
    }

    @Test
    void failedIdleOperationsRestoreDispatchAndPreserveGovernorPause() {
        var registry = new FunctionCapacityRegistry();
        var state = registry.register("echo", 2);
        assertThat(registry.runIfIdle(state.generation(), () -> false)).isFalse();
        assertThat(state.canDispatch()).isTrue();
        assertThatThrownBy(() -> registry.runIfIdle(state.generation(), () -> {
            throw new IllegalStateException("provider failed");
        })).isInstanceOf(IllegalStateException.class).hasMessage("provider failed");
        assertThat(state.canDispatch()).isTrue();
        registry.runIfIdle(state.generation(), () -> {
            registry.setEffectiveConcurrency("echo", 0);
            return false;
        });
        assertThat(state.canDispatch()).isFalse();
        registry.setEffectiveConcurrency("echo", 1);
        assertThat(state.canDispatch()).isTrue();
    }

    @Test
    void retiringAPausedGenerationCannotResumeOrNotifyItsReplacement() {
        var registry = new FunctionCapacityRegistry();
        var state = registry.register("echo", 1);
        var notifications = new AtomicInteger();
        registry.addCapacityListener(_ -> notifications.incrementAndGet());
        registry.runIfIdle(state.generation(), () -> {
            registry.remove("echo");
            var replacement = registry.register("echo", 1);
            assertThat(replacement.generation()).isNotEqualTo(state.generation());
            assertThat(replacement.canDispatch()).isTrue();
            registry.setEffectiveConcurrency("echo", 0);
            return false;
        });
        assertThat(registry.state("echo").canDispatch()).isFalse();
        assertThat(notifications).hasValue(0);
        assertThat(registry.runIfIdle(state.generation(), () -> true)).isFalse();
    }

    @Test
    void capacityIsBoundedAndALeaseGivesItsSlotBackOnce() {
        FunctionCapacityRegistry registry = new FunctionCapacityRegistry();
        FunctionCapacityState returned = registry.register("echo", 2);

        assertThat(returned).isSameAs(registry.state("echo"));
        assertThat(registry.configuredConcurrency("echo")).isEqualTo(2);
        assertThat(registry.inFlight("echo")).isZero();
        AtomicInteger releases = new AtomicInteger();
        var first = registry.tryAcquireLease(returned.generation(), releases::incrementAndGet);
        var second = registry.tryAcquireLease(returned.generation(), releases::incrementAndGet);
        assertThat(first).isNotNull();
        assertThat(second).isNotNull();
        assertThat(registry.tryAcquireLease(returned.generation(), releases::incrementAndGet)).isNull();

        first.release();
        assertThat(releases).hasValue(1);
        assertThat(registry.inFlight("echo")).isEqualTo(1);
        registry.setEffectiveConcurrency("echo", 1);
        assertThat(registry.tryAcquireLease(registry.activeGeneration("echo"), () -> { })).isNull();
        second.release();
        second.release();
        assertThat(releases).hasValue(2);
        assertThat(registry.inFlight("echo")).isZero();
    }

    @Test
    void capacityListenerFiresOnlyWhenARaiseOpensADispatchableSlot() {
        FunctionCapacityRegistry registry = new FunctionCapacityRegistry();
        AtomicInteger notifications = new AtomicInteger();
        registry.addCapacityListener(name -> notifications.incrementAndGet());

        FunctionCapacityState state = registry.register("echo", 3);
        assertThat(state.canDispatch()).isTrue();
        assertThat(registry.tryAcquireLease(registry.activeGeneration("echo"), () -> { })).isNotNull();
        assertThat(registry.tryAcquireLease(registry.activeGeneration("echo"), () -> { })).isNotNull();

        // Lower the effective limit below in-flight: the function is now full, no slot opens.
        registry.setEffectiveConcurrency("echo", 2);
        assertThat(state.canDispatch()).isFalse();
        assertThat(notifications).hasValue(0);

        // Raise it back above in-flight: a slot opens -> exactly one notification.
        registry.setEffectiveConcurrency("echo", 3);
        assertThat(state.canDispatch()).isTrue();
        assertThat(notifications).hasValue(1);

        // A raise that leaves an already-dispatchable function dispatchable is not a capacity
        // opening and must not spam listeners (the governor ticks every function every cycle).
        registry.setEffectiveConcurrency("echo", 3);
        assertThat(notifications).hasValue(1);
    }

    /** A re-registration (every FunctionService.update replays it) that raises a full
     * generation's concurrency opens a slot: listeners hear it once, after the entry lock. */
    @Test
    void reRegisteringWithAHigherConcurrencyNotifiesOnlyWhenItOpensASlot() {
        FunctionCapacityRegistry registry = new FunctionCapacityRegistry();
        registry.register("echo", 1);
        assertThat(registry.tryAcquireLease(registry.activeGeneration("echo"), () -> { })).isNotNull();
        List<String> notifications = new ArrayList<>();
        registry.addCapacityListener(name -> notifications.add(lockFreeRead(registry, name)));

        registry.register("echo", 1); // no-op update
        assertThat(notifications).isEmpty();
        registry.register("echo", 2); // full -> dispatchable
        assertThat(notifications).containsExactly("echo");
        registry.register("echo", 3); // already dispatchable: not an opening
        registry.register("echo", 1); // lowering never opens anything
        assertThat(notifications).containsExactly("echo");
    }

    /** The direct-dispatch lease (name-based acquisition) reports the release that reopens a
     * full generation, after the entry lock; any other release stays silent. */
    @Test
    void releasingANameBasedLeaseNotifiesOnlyWhenItReopensAFullGeneration() {
        FunctionCapacityRegistry registry = new FunctionCapacityRegistry();
        registry.register("echo", 2);
        DispatchLease first = registry.tryAcquireLease("echo", 2);
        DispatchLease second = registry.tryAcquireLease("echo", 2);
        assertThat(registry.tryAcquireLease("echo", 2)).isNull();
        List<String> notifications = new ArrayList<>();
        registry.addCapacityListener(name -> notifications.add(lockFreeRead(registry, name)));

        first.release(); // full -> dispatchable
        assertThat(notifications).containsExactly("echo");
        first.release(); // idempotent
        second.release(); // was already dispatchable
        assertThat(notifications).containsExactly("echo");
        assertThat(registry.inFlight("echo")).isZero();
    }

    /** An old generation's late release frees nothing the active generation can use. */
    @Test
    void aRetiredGenerationsNameBasedReleaseDoesNotNotify() {
        FunctionCapacityRegistry registry = new FunctionCapacityRegistry();
        registry.register("echo", 1);
        DispatchLease old = registry.tryAcquireLease("echo", 1);
        registry.remove("echo");
        registry.register("echo", 1);
        DispatchLease current = registry.tryAcquireLease("echo", 1);
        List<String> notifications = new ArrayList<>();
        registry.addCapacityListener(notifications::add);

        old.release();

        assertThat(notifications).isEmpty();
        assertThat(registry.inFlight("echo")).isEqualTo(1);
        current.release();
        assertThat(notifications).containsExactly("echo");
    }

    /** A listener runs after the entry lock: another thread can read the entry meanwhile. */
    private static String lockFreeRead(FunctionCapacityRegistry registry, String name) {
        try {
            CompletableFuture.supplyAsync(() -> registry.state(name)).get(1, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError("listener ran while the entry lock was held", e);
        }
        return name;
    }

    @Test
    void configuredConcurrencyAndRemovalAreSafe() {
        FunctionCapacityRegistry registry = new FunctionCapacityRegistry();
        registry.register("echo", 6);
        registry.setEffectiveConcurrency("echo", 4);
        registry.register("echo", 3);
        assertThat(registry.configuredConcurrency("echo")).isEqualTo(3);
        assertThat(registry.effectiveConcurrency("echo")).isEqualTo(3);

        registry.remove("echo");
        assertThat(registry.inFlight("echo")).isZero();
        assertThat(registry.tryAcquireLease(registry.activeGeneration("echo"), () -> { })).isNull();
    }

    @Test
    void lateReleaseCannotAffectReRegisteredGeneration() {
        FunctionCapacityRegistry registry = new FunctionCapacityRegistry();
        FunctionCapacityState oldState = registry.register("echo", 1);
        assertThat(registry.tryAcquireLease(registry.activeGeneration("echo"), () -> { })).isNotNull();

        registry.remove("echo");
        assertThat(oldState.tryAcquireSlot()).isFalse();
        oldState.releaseSlot();
        assertThat(oldState.inFlight()).isZero();
        registry.register("echo", 1);
        assertThat(registry.tryAcquireLease(registry.activeGeneration("echo"), () -> { })).isNotNull();
        oldState.releaseSlot(); // a late duplicate: nothing held, nothing released
        assertThat(registry.inFlight("echo")).isEqualTo(1);
    }

    @Test
    void removedReturnedStateCannotAcquireAndLateDirectReleaseDoesNotTouchNewGeneration() {
        FunctionCapacityRegistry registry = new FunctionCapacityRegistry();
        FunctionCapacityState oldState = registry.register("echo", 1);
        assertThat(oldState.tryAcquireSlot()).isTrue();

        registry.remove("echo");
        assertThat(oldState.tryAcquireSlot()).isFalse();

        // once the last slot drains the generation is dropped, so the next registration is new
        oldState.releaseSlot();
        assertThat(oldState.inFlight()).isZero();

        FunctionCapacityState newState = registry.register("echo", 1);
        assertThat(newState).isNotSameAs(oldState);
        assertThat(newState.tryAcquireSlot()).isTrue();
        oldState.releaseSlot(); // a late duplicate: nothing held, nothing released
        assertThat(registry.inFlight("echo")).isEqualTo(1);
    }

    @Test
    void uniqueRemovedFunctionsDoNotRetainLifecycleEntries() {
        FunctionCapacityRegistry registry = new FunctionCapacityRegistry();

        for (int i = 0; i < 1_000; i++) {
            String functionName = "function-" + i;
            registry.register(functionName, 1);
            registry.remove(functionName);
        }

        assertThat(registry.entryCount()).isZero();
    }

    @Test
    void differentFunctionsDoNotShareLifecycleLock() throws Exception {
        CountDownLatch firstLockHeld = new CountDownLatch(1);
        CountDownLatch releaseFirstLock = new CountDownLatch(1);
        FunctionCapacityRegistry registry = new FunctionCapacityRegistry();
        registry.register("first", 1);
        registry.register("second", 1);

        // Own threads, not the common pool: the first task parks holding the first function's
        // lock, and on a two-core runner the pool's single worker would never start the second.
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            CompletableFuture<Boolean> first = CompletableFuture.supplyAsync(() ->
                    registry.withActiveGeneration(registry.activeGeneration("first"), () -> {
                        firstLockHeld.countDown();
                        await(releaseFirstLock);
                        return true;
                    }), workers);
            assertThat(firstLockHeld.await(1, TimeUnit.SECONDS)).isTrue();
            CompletableFuture<Boolean> second =
                    CompletableFuture.supplyAsync(() -> registry.tryAcquireLease("second", 1) != null, workers);

            assertThat(second.get(1, TimeUnit.SECONDS)).isTrue();
            releaseFirstLock.countDown();
            assertThat(first.get(1, TimeUnit.SECONDS)).isTrue();
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void removalWithoutActiveSlotsAllowsImmediateReRegistration() {
        FunctionCapacityRegistry registry = new FunctionCapacityRegistry();
        registry.register("echo", 2);
        registry.remove("echo");

        registry.register("echo", 3);

        assertThat(registry.configuredConcurrency("echo")).isEqualTo(3);
        assertThat(registry.inFlight("echo")).isZero();
    }

    @Test
    void directDeactivationOfIdleReturnedStateRemovesRegistryEntry() {
        FunctionCapacityRegistry registry = new FunctionCapacityRegistry();
        FunctionCapacityState state = registry.register("echo", 1);

        state.deactivate();

        assertThat(registry.state("echo")).isNull();
        assertThat(registry.entryCount()).isZero();
    }

    @Test
    void concurrentAcquisitionNeverExceedsConfiguredBound() throws Exception {
        FunctionCapacityState state = new FunctionCapacityRegistry().register("concurrent", 8);
        ExecutorService workers = Executors.newFixedThreadPool(32);
        CountDownLatch ready = new CountDownLatch(32);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch acquired = new CountDownLatch(8);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger maxInFlight = new AtomicInteger();
        List<Future<?>> tasks = new ArrayList<>();

        try {
            for (int i = 0; i < 32; i++) {
                tasks.add(workers.submit(() -> {
                    ready.countDown();
                    await(start);
                    if (state.tryAcquireSlot()) {
                        maxInFlight.accumulateAndGet(state.inFlight(), Math::max);
                        acquired.countDown();
                        await(release);
                        state.releaseSlot();
                    }
                }));
            }
            assertThat(ready.await(1, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(acquired.await(1, TimeUnit.SECONDS)).isTrue();
            release.countDown();
            workers.shutdown();
            assertThat(workers.awaitTermination(1, TimeUnit.SECONDS)).isTrue();
            for (Future<?> task : tasks) {
                task.get(1, TimeUnit.SECONDS);
            }
        } finally {
            workers.shutdownNow();
        }

        assertThat(maxInFlight).hasValue(8);
        assertThat(state.inFlight()).isLessThanOrEqualTo(state.effectiveConcurrency());
        assertThat(state.inFlight()).isLessThanOrEqualTo(state.configuredConcurrency());
    }

    @Test
    void concurrentAcquisitionNeverExceedsLoweredEffectiveBound() throws Exception {
        FunctionCapacityRegistry registry = new FunctionCapacityRegistry();
        registry.register("echo", 8);
        registry.setEffectiveConcurrency("echo", 2);
        ExecutorService workers = Executors.newFixedThreadPool(32);
        CountDownLatch ready = new CountDownLatch(32);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch acquired = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger maxInFlight = new AtomicInteger();
        List<Future<?>> tasks = new ArrayList<>();

        try {
            for (int i = 0; i < 32; i++) {
                tasks.add(workers.submit(() -> {
                    ready.countDown();
                    await(start);
                    var lease = registry.tryAcquireLease(registry.activeGeneration("echo"), () -> { });
                    if (lease != null) {
                        maxInFlight.accumulateAndGet(registry.inFlight("echo"), Math::max);
                        acquired.countDown();
                        await(release);
                        lease.release();
                    }
                }));
            }
            assertThat(ready.await(1, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(acquired.await(1, TimeUnit.SECONDS)).isTrue();
            release.countDown();
            workers.shutdown();
            assertThat(workers.awaitTermination(1, TimeUnit.SECONDS)).isTrue();
            for (Future<?> task : tasks) {
                task.get(1, TimeUnit.SECONDS);
            }
        } finally {
            workers.shutdownNow();
        }

        assertThat(maxInFlight).hasValue(2);
        assertThat(registry.inFlight("echo")).isLessThanOrEqualTo(registry.effectiveConcurrency("echo"));
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }
    @Test
    void removeAndReRegisterMintANewIdentityAndFenceTheOldLease() {
        FunctionCapacityRegistry registry = new FunctionCapacityRegistry();
        registry.register("echo", 2);
        FunctionGeneration retiring = registry.activeGeneration("echo");
        DispatchLease oldLease = registry.tryAcquireLease("echo", 2);
        assertThat(oldLease.generation()).isEqualTo(retiring);

        registry.remove("echo");
        assertThat(registry.activeGeneration("echo"))
                .as("a retired generation is no longer the active identity")
                .isNull();

        registry.register("echo", 2);
        FunctionGeneration current = registry.activeGeneration("echo");
        assertThat(current.supersedes(retiring)).isTrue();
        assertThat(registry.tryAcquireLease("echo", 2).generation()).isEqualTo(current);
        assertThat(registry.inFlight("echo")).isEqualTo(1);

        // The late release belongs to the retired generation: it drains that one only.
        oldLease.release();

        assertThat(registry.activeGeneration("echo")).isEqualTo(current);
        assertThat(registry.inFlight("echo")).isEqualTo(1);
    }

    @Test
    void aGenerationClosesOnlyOnceItsLastSlotComesBack() {
        FunctionCapacityRegistry registry = new FunctionCapacityRegistry();
        FunctionCapacityState state = registry.register("echo", 2);
        assertThat(state.phase()).isEqualTo(GenerationPhase.ACTIVE);
        DispatchLease lease = registry.tryAcquireLease("echo", 2);

        registry.remove("echo");

        assertThat(state.phase())
                .as("removal with work in flight retires, it does not close")
                .isEqualTo(GenerationPhase.RETIRING);

        lease.release();

        assertThat(state.phase()).isEqualTo(GenerationPhase.CLOSED);
        assertThat(registry.entryCount()).isZero();

        // A late duplicate release cannot reopen or recreate anything.
        lease.release();
        assertThat(registry.entryCount()).isZero();
    }

    @Test
    void reRegistersWhileRemovedFunctionStillDrains() {
        FunctionCapacityRegistry registry = new FunctionCapacityRegistry();
        registry.register("fn", 2);
        var oldLease = registry.tryAcquireLease("fn", 2);
        assertThat(oldLease).isNotNull();
        registry.remove("fn");

        FunctionCapacityState state = registry.register("fn", 4);

        assertThat(state.isActive()).isTrue();
        assertThat(state.configuredConcurrency()).isEqualTo(4);
        assertThat(state.effectiveConcurrency()).isEqualTo(4);
        oldLease.release();
        assertThat(registry.inFlight("fn")).isZero();
    }

    @Test
    void observesRemovedGenerationUntilItsLeaseDrains() {
        FunctionCapacityRegistry registry = new FunctionCapacityRegistry();
        assertThat(registry.retiredGenerationCount()).isZero();
        registry.register("fn", 1);
        DispatchLease lease = registry.tryAcquireLease("fn", 1);

        registry.remove("fn");

        assertThat(registry.retiredGenerationCount()).isEqualTo(1);
        lease.release();
        assertThat(registry.retiredGenerationCount()).isZero();
    }

    @Test
    void observesOldGenerationWhileReplacementIsActive() {
        FunctionCapacityRegistry registry = new FunctionCapacityRegistry();
        registry.register("fn", 1);
        DispatchLease oldLease = registry.tryAcquireLease("fn", 1);
        registry.remove("fn");

        registry.register("fn", 1);

        assertThat(registry.retiredGenerationCount()).isEqualTo(1);
        oldLease.release();
        assertThat(registry.retiredGenerationCount()).isZero();
    }


    /**
     * Who is active is a read the scheduler makes inside its own gate, on every selection. It
     * must not wait for the function's lock, which an admission or a release can be holding.
     */
    @Test
    void readingTheActiveGenerationDoesNotWaitForTheFunctionsLock() throws Exception {
        FunctionCapacityRegistry registry = new FunctionCapacityRegistry();
        registry.register("fn", 2);
        FunctionGeneration generation = registry.activeGeneration("fn");
        CountDownLatch holding = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try {
            threads.submit(() -> registry.withActiveGeneration(generation, () -> {
                holding.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                return null;
            }));
            assertThat(holding.await(2, TimeUnit.SECONDS)).isTrue();

            var reads = threads.submit(() -> List.of(registry.activeGeneration("fn"), registry.state("fn").generation()));

            assertThat(reads.get(1, TimeUnit.SECONDS)).containsExactly(generation, generation);
        } finally {
            release.countDown();
            threads.shutdownNow();
        }
    }

    @Test
    void theActiveGenerationReadFollowsRegistrationRemovalAndReRegistration() {
        FunctionCapacityRegistry registry = new FunctionCapacityRegistry();
        assertThat(registry.activeGeneration("fn")).isNull();
        registry.register("fn", 1);
        FunctionGeneration first = registry.activeGeneration("fn");
        DispatchOwnership held = registry.tryAcquireLease(first, () -> { });

        registry.remove("fn");
        assertThat(registry.activeGeneration("fn")).isNull();
        assertThat(registry.state("fn")).isNull();

        registry.register("fn", 1);
        FunctionGeneration second = registry.activeGeneration("fn");
        assertThat(second).isNotNull().isNotEqualTo(first);
        assertThat(registry.state("fn").generation()).isEqualTo(second);

        held.release();
        assertThat(registry.activeGeneration("fn")).isEqualTo(second);
    }

    /** #288: whichever generation drains last, a fully drained retired entry leaves the map. */
    @Test
    void theLastRetiredGenerationToDrainRemovesTheEntry() {
        for (boolean newerFirst : new boolean[]{true, false}) {
            var registry = new FunctionCapacityRegistry();
            registry.register("fn", 1);
            var oldLease = registry.tryAcquireLease("fn", 1);
            registry.remove("fn");
            registry.register("fn", 1);
            var newLease = registry.tryAcquireLease("fn", 1);
            registry.remove("fn");

            if (newerFirst) { newLease.release(); oldLease.release(); }
            else { oldLease.release(); newLease.release(); }

            assertThat(registry.state("fn")).isNull();
            assertThat(registry.entryCount()).as("newerFirst=%s", newerFirst).isZero();
            assertThat(registry.retiredGenerationCount()).isZero();
        }
    }

    /** #288: an old generation draining must not take an active, idle replacement with it. */
    @Test
    void anOldGenerationDrainingKeepsAnActiveReplacement() {
        var registry = new FunctionCapacityRegistry();
        registry.register("fn", 1);
        var oldLease = registry.tryAcquireLease("fn", 1);
        registry.remove("fn");
        var replacement = registry.register("fn", 1);

        oldLease.release();

        assertThat(registry.entryCount()).isEqualTo(1);
        assertThat(registry.state("fn")).isSameAs(replacement);
        assertThat(registry.retiredGenerationCount()).isZero();
    }

    /** #289: a standalone acquisition that saw no entry must not reconfigure the lifecycle registration made meanwhile. */
    @Test
    void aDelayedStandaloneAcquisitionKeepsTheLifecycleConcurrency() throws Exception {
        var registry = new FunctionCapacityRegistry();
        var observedAbsent = new java.util.concurrent.CountDownLatch(1);
        var resume = new java.util.concurrent.CountDownLatch(1);
        var armed = new java.util.concurrent.atomic.AtomicBoolean(true);
        var paused = new java.util.concurrent.ConcurrentHashMap<String, Object>() {
            @Override
            public Object get(Object key) {
                Object value = super.get(key);
                if (value == null && Thread.currentThread().getName().equals("standalone") && armed.compareAndSet(true, false)) {
                    observedAbsent.countDown();
                    try {
                        resume.await(10, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return value;
            }
        };
        var field = FunctionCapacityRegistry.class.getDeclaredField("entries");
        field.setAccessible(true);
        field.set(registry, paused);
        var acquisition = new java.util.concurrent.FutureTask<>(() -> registry.tryAcquireLease("fn", 99));
        var thread = new Thread(acquisition, "standalone");
        thread.start();
        assertThat(observedAbsent.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        var generation = registry.register("fn", 1).generation();

        resume.countDown();
        var lease = acquisition.get(10, java.util.concurrent.TimeUnit.SECONDS);

        assertThat(registry.configuredConcurrency("fn")).isEqualTo(1);
        assertThat(lease.generation()).isEqualTo(generation);
        lease.release();
        thread.join(1000);
    }

    /** #289: without a lifecycle owner, standalone acquisition still configures the function. */
    @Test
    void standaloneOnlyAcquisitionStillUpdatesConcurrency() {
        var registry = new FunctionCapacityRegistry();
        registry.tryAcquireLease("fn", 2).release();
        registry.tryAcquireLease("fn", 5).release();
        assertThat(registry.configuredConcurrency("fn")).isEqualTo(5);
        registry.register("fn", 3);
        assertThat(registry.configuredConcurrency("fn")).isEqualTo(3);
    }
}
