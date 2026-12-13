package it.unimib.datai.nanofaas.controlplane.deployment;

import it.unimib.datai.nanofaas.controlplaneapi.deployment.ManagedDeploymentTarget;
import it.unimib.datai.nanofaas.controlplane.service.WakeUpMeters;
import it.unimib.datai.nanofaas.controlplane.capacity.FunctionCapacityRegistry;
import it.unimib.datai.nanofaas.executionruntimeapi.FunctionGeneration;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.Future;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DeploymentWakeUpCoordinatorTest {

    private final ManagedDeploymentTarget target = new ManagedDeploymentTarget("echo", "k8s");

    @Test
    void removalFenceRejectsPausedOldPublicationAndAllowsReplacementGeneration() throws Exception {
        FunctionCapacityRegistry generations = generations();
        FunctionGeneration oldGeneration = generations.activeGeneration("echo");
        ScheduledThreadPoolExecutor scheduler = scheduler();
        DeploymentWakeUpCoordinator coordinator = new DeploymentWakeUpCoordinator(generations, scheduler);
        CountDownLatch oldPublicationPaused = new CountDownLatch(1);
        CountDownLatch allowOldPublication = new CountDownLatch(1);
        AtomicInteger oldCallbacks = new AtomicInteger();

        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Future<DeploymentWakeUpCoordinator.WakeUpLease> oldPublication = executor.submit(() -> {
                oldPublicationPaused.countDown();
                await(allowOldPublication);
                return coordinator.protectAndScaleUp(
                        oldGeneration, target, Long.MAX_VALUE, oldCallbacks::incrementAndGet);
            });
            assertThat(oldPublicationPaused.await(1, TimeUnit.SECONDS)).isTrue();

            coordinator.removeFunctionState("echo");
            assertThat(generations.activeGeneration("echo")).isEqualTo(oldGeneration);
            allowOldPublication.countDown();

            org.assertj.core.api.Assertions.assertThatThrownBy(
                            () -> oldPublication.get(1, TimeUnit.SECONDS))
                    .hasRootCauseMessage("DEPLOYMENT_WAKE_UP_REMOVED");
            assertThat(coordinator.scaleDownIfUnprotected(oldGeneration, target, () -> {
                oldCallbacks.incrementAndGet();
                return true;
            })).isFalse();
            assertThat(oldCallbacks).hasValue(0);
            assertThat(WakeUpMeters.trackedGenerations(coordinator)).isZero();
            assertThat(scheduler.getQueue()).isEmpty();

            generations.remove("echo");
            generations.register("echo", 1);
            FunctionGeneration replacement = generations.activeGeneration("echo");
            assertThat(replacement).isNotEqualTo(oldGeneration);
            AtomicInteger replacementCallbacks = new AtomicInteger();
            DeploymentWakeUpCoordinator.WakeUpLease lease = coordinator.protectAndScaleUp(
                    replacement, target, Long.MAX_VALUE, replacementCallbacks::incrementAndGet);

            assertThat(replacementCallbacks).hasValue(1);
            assertThat(WakeUpMeters.trackedGenerations(coordinator)).isEqualTo(1);
            assertThat(WakeUpMeters.protectedFunctions(coordinator)).isEqualTo(1);
            assertThat(scheduler.getQueue()).hasSize(1);

            lease.close();
            generations.remove("echo");
            coordinator.removeFunctionState("echo");
            assertThat(WakeUpMeters.trackedGenerations(coordinator)).isZero();
            assertThat(scheduler.getQueue()).isEmpty();
        } finally {
            allowOldPublication.countDown();
            coordinator.close();
            scheduler.shutdownNow();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void statePublicationIsAtomicWithRemovalAndClose(boolean close) throws Exception {
        FunctionCapacityRegistry generations = generations();
        FunctionGeneration generation = generations.activeGeneration("echo");
        ScheduledThreadPoolExecutor scheduler = scheduler();
        DeploymentWakeUpCoordinator coordinator = new DeploymentWakeUpCoordinator(generations, scheduler);
        BlockingComputeMap<FunctionGeneration, Object> states = new BlockingComputeMap<>();
        replaceMap(coordinator, "functions", states);

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<?> publication = executor.submit(() -> coordinator.protectAndScaleUp(
                    generation, target, Long.MAX_VALUE, () -> { }));
            assertThat(states.publicationEntered.await(1, TimeUnit.SECONDS)).isTrue();
            AtomicReference<Thread> lifecycleThread = new AtomicReference<>();
            Future<?> lifecycle = executor.submit(() -> {
                lifecycleThread.set(Thread.currentThread());
                if (close) coordinator.close();
                else coordinator.removeFunctionState("echo");
            });

            awaitDoneOrMonitorBlocked(lifecycle, lifecycleThread);
            states.allowPublication.countDown();
            lifecycle.get(1, TimeUnit.SECONDS);
            try {
                publication.get(1, TimeUnit.SECONDS);
            } catch (java.util.concurrent.ExecutionException expectedRetirement) {
                assertThat(expectedRetirement).hasRootCauseMessage(
                        close ? "DEPLOYMENT_WAKE_UP_CLOSED" : "DEPLOYMENT_WAKE_UP_REMOVED");
            }

            assertThat(WakeUpMeters.trackedGenerations(coordinator)).isZero();
            assertThat(scheduler.getQueue()).isEmpty();
        } finally {
            states.allowPublication.countDown();
            coordinator.close();
            scheduler.shutdownNow();
        }
    }

    @Test
    void leaseCloseAndExpiryRemoveQueuedTasksAndReleaseOwnershipExactlyOnce() {
        FunctionCapacityRegistry generations = new FunctionCapacityRegistry();
        generations.register("echo", 1);
        FunctionGeneration generation = generations.activeGeneration("echo");
        AtomicLong nanoTime = new AtomicLong(10);
        long firstDeadline = Duration.ofDays(1).toNanos();
        long secondDeadline = Duration.ofDays(2).toNanos();
        ScheduledThreadPoolExecutor scheduler = scheduler();
        try { // NOSONAR (java:S2093): teardown is shutdownNow(), not a blocking close()
            DeploymentWakeUpCoordinator coordinator =
                    new DeploymentWakeUpCoordinator(generations, scheduler, nanoTime::get);
            DeploymentWakeUpCoordinator.WakeUpLease first = coordinator.protectAndScaleUp(
                    generation, target, firstDeadline, () -> { });

            assertThat(WakeUpMeters.protectedFunctions(coordinator)).isEqualTo(1);
            assertThat(scheduler.getQueue()).hasSize(1);
            first.close();
            first.close();
            assertThat(WakeUpMeters.protectedFunctions(coordinator)).isZero();
            assertThat(scheduler.getQueue()).isEmpty();

            coordinator.protectAndScaleUp(generation, target, secondDeadline, () -> { });
            nanoTime.set(secondDeadline);
            ((Runnable) scheduler.getQueue().peek()).run();
            assertThat(WakeUpMeters.protectedFunctions(coordinator)).isZero();
            assertThat(scheduler.getQueue()).isEmpty();
            assertThat(coordinator.scaleDownIfUnprotected(generation, target, () -> true)).isTrue();
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void replacementLeaseRemovalAndCloseCannotCrossGenerationsOrLeaveTimers() {
        FunctionCapacityRegistry generations = new FunctionCapacityRegistry();
        generations.register("echo", 1);
        FunctionGeneration oldGeneration = generations.activeGeneration("echo");
        AtomicLong nanoTime = new AtomicLong(10);
        long firstDeadline = Duration.ofDays(1).toNanos();
        long secondDeadline = Duration.ofDays(2).toNanos();
        ScheduledThreadPoolExecutor scheduler = scheduler();
        try { // NOSONAR (java:S2093): teardown is shutdownNow(), not a blocking close()
            DeploymentWakeUpCoordinator coordinator =
                    new DeploymentWakeUpCoordinator(generations, scheduler, nanoTime::get);
            DeploymentWakeUpCoordinator.WakeUpLease old = coordinator.protectAndScaleUp(
                    oldGeneration, target, firstDeadline, () -> { });
            generations.remove("echo");
            coordinator.removeFunctionState("echo");
            generations.register("echo", 1);
            FunctionGeneration replacementGeneration = generations.activeGeneration("echo");
            DeploymentWakeUpCoordinator.WakeUpLease replacement = coordinator.protectAndScaleUp(
                    replacementGeneration, target, secondDeadline, () -> { });

            old.close();
            assertThat(WakeUpMeters.protectedFunctions(coordinator)).isEqualTo(1);
            assertThat(scheduler.getQueue()).hasSize(1);
            assertThat(coordinator.scaleDownIfUnprotected(replacementGeneration, target, () -> true)).isFalse();

            coordinator.close();
            replacement.close();
            AtomicInteger postCloseScaleDowns = new AtomicInteger();
            assertThat(coordinator.scaleDownIfUnprotected(replacementGeneration, target, () -> {
                postCloseScaleDowns.incrementAndGet();
                return true;
            })).isFalse();
            assertThat(postCloseScaleDowns).hasValue(0);
            assertThat(WakeUpMeters.protectedFunctions(coordinator)).isZero();
            assertThat(scheduler.getQueue()).isEmpty();
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void scaleDown_waitsForWakeUpCriticalSectionAndCannotRunAfterScaleUp() throws Exception {
        FunctionCapacityRegistry generations = generations();
        FunctionGeneration generation = generations.activeGeneration("echo");
        ScheduledThreadPoolExecutor scheduler = scheduler();
        DeploymentWakeUpCoordinator coordinator = new DeploymentWakeUpCoordinator(generations, scheduler);
        List<Integer> replicaChanges = new CopyOnWriteArrayList<>();
        CountDownLatch downscaleEntered = new CountDownLatch(1);
        CountDownLatch allowDownscale = new CountDownLatch(1);
        CountDownLatch wakeUpStarted = new CountDownLatch(1);

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            var downscale = executor.submit((java.util.concurrent.Callable<Boolean>) () -> coordinator.scaleDownIfUnprotected(generation, target, () -> {
                downscaleEntered.countDown();
                await(allowDownscale);
                replicaChanges.add(0);
                return true;
            }));
            assertThat(downscaleEntered.await(1, TimeUnit.SECONDS)).isTrue();

            var wakeUp = executor.submit(() -> {
                wakeUpStarted.countDown();
                coordinator.protectAndScaleUp(generation, target, System.nanoTime() + Duration.ofSeconds(1).toNanos(),
                        () -> replicaChanges.add(1));
            });
            assertThat(wakeUpStarted.await(1, TimeUnit.SECONDS)).isTrue();
            allowDownscale.countDown();

            assertThat(downscale.get(1, TimeUnit.SECONDS)).isTrue();
            wakeUp.get(1, TimeUnit.SECONDS);
        }

        assertThat(replicaChanges).containsExactly(0, 1);
        scheduler.shutdownNow();
    }

    @Test
    void removalRetiresImmediatelyButKeepsStateUntilBlockedScaleUpDrains() throws Exception {
        FunctionCapacityRegistry generations = generations();
        FunctionGeneration generation = generations.activeGeneration("echo");
        ScheduledThreadPoolExecutor scheduler = scheduler();
        DeploymentWakeUpCoordinator coordinator = new DeploymentWakeUpCoordinator(generations, scheduler);
        CountDownLatch callbackEntered = new CountDownLatch(1);
        CountDownLatch releaseCallback = new CountDownLatch(1);

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<?> wakeUp = executor.submit(() -> coordinator.protectAndScaleUp(
                    generation, target, Long.MAX_VALUE, () -> {
                        callbackEntered.countDown();
                        await(releaseCallback);
                    }));
            assertThat(callbackEntered.await(1, TimeUnit.SECONDS)).isTrue();
            Future<?> removal = executor.submit(() -> coordinator.removeFunctionState("echo"));
            try {
                removal.get(1, TimeUnit.SECONDS);
                assertThat(WakeUpMeters.trackedGenerations(coordinator)).isEqualTo(1);
                assertThat(WakeUpMeters.protectedFunctions(coordinator)).isZero();
            } finally {
                releaseCallback.countDown();
            }
            wakeUp.get(1, TimeUnit.SECONDS);
            assertThat(WakeUpMeters.trackedGenerations(coordinator)).isZero();
            assertThat(scheduler.getQueue()).isEmpty();
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void staleGenerationDownscaleNeverRunsItsCallback() {
        FunctionCapacityRegistry generations = generations();
        FunctionGeneration stale = generations.activeGeneration("echo");
        ScheduledThreadPoolExecutor scheduler = scheduler();
        DeploymentWakeUpCoordinator coordinator = new DeploymentWakeUpCoordinator(generations, scheduler);
        generations.remove("echo");
        generations.register("echo", 1);
        AtomicInteger callbacks = new AtomicInteger();

        assertThat(coordinator.scaleDownIfUnprotected(stale, target, () -> {
            callbacks.incrementAndGet();
            return true;
        })).isFalse();
        assertThat(callbacks).hasValue(0);
        scheduler.shutdownNow();
    }

    @Test
    void exactOldAndReplacementExpiryCallbacksCannotCrossLeaseOwnership() {
        FunctionCapacityRegistry generations = generations();
        FunctionGeneration generation = generations.activeGeneration("echo");
        AtomicLong nanoTime = new AtomicLong(0);
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        List<Runnable> callbacks = new CopyOnWriteArrayList<>();
        List<AtomicBoolean> queuedTasks = new CopyOnWriteArrayList<>();
        AtomicInteger queueSize = new AtomicInteger();
        when(scheduler.schedule(any(Runnable.class), anyLong(), eq(TimeUnit.NANOSECONDS)))
                .thenAnswer(invocation -> {
                    callbacks.add(invocation.getArgument(0, Runnable.class));
                    AtomicBoolean queued = new AtomicBoolean(true);
                    queuedTasks.add(queued);
                    queueSize.incrementAndGet();
                    ScheduledFuture<?> future = mock(ScheduledFuture.class);
                    when(future.cancel(false)).thenAnswer(ignored -> {
                        if (queued.compareAndSet(true, false)) queueSize.decrementAndGet();
                        return true;
                    });
                    return future;
                });
        DeploymentWakeUpCoordinator coordinator =
                new DeploymentWakeUpCoordinator(generations, scheduler, nanoTime::get);
        long oldDeadline = 10;
        long replacementDeadline = 20;

        coordinator.protectAndScaleUp(generation, target, oldDeadline, () -> { });
        coordinator.protectAndScaleUp(generation, target, replacementDeadline, () -> { });
        assertThat(queueSize).hasValue(1);

        nanoTime.set(oldDeadline);
        callbacks.get(0).run();
        assertThat(WakeUpMeters.protectedFunctions(coordinator)).isEqualTo(1);
        assertThat(queueSize).hasValue(1);

        nanoTime.set(replacementDeadline);
        if (queuedTasks.get(1).compareAndSet(true, false)) queueSize.decrementAndGet();
        callbacks.get(1).run();
        assertThat(WakeUpMeters.protectedFunctions(coordinator)).isZero();
        assertThat(queueSize).hasValue(0);
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(1, TimeUnit.SECONDS)) {
                throw new AssertionError("timed out waiting for downscale");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private static ScheduledThreadPoolExecutor scheduler() {
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1);
        scheduler.setRemoveOnCancelPolicy(true);
        return scheduler;
    }

    private static FunctionCapacityRegistry generations() {
        FunctionCapacityRegistry generations = new FunctionCapacityRegistry();
        generations.register("echo", 1);
        return generations;
    }

    private static void replaceMap(Object owner, String fieldName, Object replacement) throws Exception {
        java.lang.reflect.Field field = owner.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(owner, replacement);
    }

    private static void awaitDoneOrMonitorBlocked(Future<?> lifecycle, AtomicReference<Thread> thread) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        while (!lifecycle.isDone()) {
            Thread current = thread.get();
            if (current != null && current.getState() == Thread.State.BLOCKED) return;
            if (System.nanoTime() >= deadline) throw new AssertionError("lifecycle did not return or block on admission");
            Thread.onSpinWait();
        }
    }

    private static final class BlockingComputeMap<K, V> extends ConcurrentHashMap<K, V> {
        private final CountDownLatch publicationEntered = new CountDownLatch(1);
        private final CountDownLatch allowPublication = new CountDownLatch(1);

        @Override
        public V computeIfAbsent(K key, Function<? super K, ? extends V> mappingFunction) {
            publicationEntered.countDown();
            await(allowPublication);
            return super.computeIfAbsent(key, mappingFunction);
        }
    }
}
