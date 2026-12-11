package it.unimib.datai.nanofaas.controlplane.capacity;

import it.unimib.datai.nanofaas.controlplaneapi.capacity.InvocationQuotaExceededException;
import it.unimib.datai.nanofaas.executionruntimeapi.FunctionGeneration;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WaiterCapacityTest {

    @Test
    void reservationsEnforceGlobalAndPerFunctionCapsAndDrainExactlyOnce() {
        FunctionCapacityRegistry generations = new FunctionCapacityRegistry();
        generations.register("a", 1);
        generations.register("b", 1);
        WaiterCapacity capacity = new WaiterCapacity(generations, 2, 1);

        WaiterCapacity.Waiter first = capacity.reserve(generations.activeGeneration("a"));
        assertThatThrownBy(() -> capacity.reserve(generations.activeGeneration("a")))
                .isInstanceOfSatisfying(InvocationQuotaExceededException.class,
                        failure -> assertThat(failure.resource())
                                .isEqualTo(InvocationQuotaExceededException.Resource.WAITER));
        WaiterCapacity.Waiter second = capacity.reserve(generations.activeGeneration("b"));
        var generationB = generations.activeGeneration("b");
        assertThatThrownBy(() -> capacity.reserve(generationB))
                .isInstanceOf(InvocationQuotaExceededException.class);

        assertThat(capacity.reservedGlobally()).isEqualTo(2);
        assertThat(capacity.retainedWaiters()).isEqualTo(2);
        first.close();
        first.close();
        second.close();

        assertThat(capacity.reservedGlobally()).isZero();
        assertThat(capacity.reservedForFunction("a")).isZero();
        assertThat(capacity.reservedForFunction("b")).isZero();
        assertThat(capacity.retainedWaiters()).isZero();
    }

    @Test
    void lateOldGenerationCloseCannotReleaseAReplacementWaiter() {
        FunctionCapacityRegistry generations = new FunctionCapacityRegistry();
        generations.register("fn", 1);
        WaiterCapacity capacity = new WaiterCapacity(generations, 2, 2);
        FunctionGeneration oldGeneration = generations.activeGeneration("fn");
        WaiterCapacity.Waiter old = capacity.reserve(oldGeneration);

        generations.remove("fn");
        generations.register("fn", 1);
        FunctionGeneration replacementGeneration = generations.activeGeneration("fn");
        WaiterCapacity.Waiter replacement = capacity.reserve(replacementGeneration);

        assertThat(capacity.reservedForGeneration(oldGeneration)).isOne();
        assertThat(capacity.reservedForGeneration(replacementGeneration)).isOne();

        old.close();
        old.close();
        assertThat(capacity.reservedGlobally()).isOne();
        assertThat(capacity.reservedForFunction("fn")).isOne();
        assertThat(capacity.reservedForGeneration(oldGeneration)).isZero();
        assertThat(capacity.reservedForGeneration(replacementGeneration)).isOne();
        replacement.close();
        assertThat(capacity.reservedGlobally()).isZero();
        assertThat(capacity.reservedForGeneration(replacementGeneration)).isZero();
        assertThat(capacity.retainedWaiters()).isZero();
    }

    @Test
    void closeFencesAdmissionAndDrainsPublishedWaiters() {
        FunctionCapacityRegistry generations = new FunctionCapacityRegistry();
        generations.register("fn", 1);
        WaiterCapacity capacity = new WaiterCapacity(generations, 2, 2);
        WaiterCapacity.Waiter waiter = capacity.reserve(generations.activeGeneration("fn"));

        capacity.close();

        assertThat(capacity.reservedGlobally()).isZero();
        assertThat(capacity.retainedWaiters()).isZero();
        waiter.close();
        var generationFn = generations.activeGeneration("fn");
        assertThatThrownBy(() -> capacity.reserve(generationFn))
                .isInstanceOf(InvocationQuotaExceededException.class);
    }

    /**
     * Waiters of different functions share no lock. A reservation that waits for its own
     * function's lock must not hold up a reservation for another function: every caller of every
     * function used to queue behind one global lock.
     */
    @Test
    void aWaiterForOneFunctionDoesNotQueueBehindAnotherFunctionsReservation() throws Exception {
        FunctionCapacityRegistry generations = new FunctionCapacityRegistry();
        generations.register("a", 1);
        generations.register("b", 1);
        WaiterCapacity capacity = new WaiterCapacity(generations, 10, 10);
        FunctionGeneration a = generations.activeGeneration("a");
        FunctionGeneration b = generations.activeGeneration("b");
        CountDownLatch holding = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService threads = Executors.newFixedThreadPool(3);
        try {
            threads.submit(() -> generations.withActiveGeneration(a, () -> {
                holding.countDown();
                awaitQuietly(release);
                return null;
            }));
            assertThat(holding.await(2, TimeUnit.SECONDS)).isTrue();
            CompletableFuture<WaiterCapacity.Waiter> waitingForA = new CompletableFuture<>();
            Thread reserverOfA = new Thread(() -> waitingForA.complete(capacity.reserve(a)));
            reserverOfA.start();
            await().atMost(Duration.ofSeconds(2)).until(() -> reserverOfA.getState() == Thread.State.WAITING);

            Future<WaiterCapacity.Waiter> forB = threads.submit(() -> capacity.reserve(b));

            assertThat(forB.get(1, TimeUnit.SECONDS)).isNotNull();
            release.countDown();
            assertThat(waitingForA.get(2, TimeUnit.SECONDS)).isNotNull();
        } finally {
            release.countDown();
            threads.shutdownNow();
        }
    }

    /** Whatever interleaving a close meets, nothing is left retained or reserved after it. */
    @Test
    void closeRacingReservationsLeavesNoWaiterAndNoReservation() throws Exception {
        for (int round = 0; round < 50; round++) {
            FunctionCapacityRegistry generations = new FunctionCapacityRegistry();
            generations.register("fn", 1);
            WaiterCapacity capacity = new WaiterCapacity(generations, 10_000, 10_000);
            FunctionGeneration generation = generations.activeGeneration("fn");
            CyclicBarrier start = new CyclicBarrier(5);
            ExecutorService threads = Executors.newFixedThreadPool(5);
            try {
                List<Future<?>> reservers = new ArrayList<>();
                for (int t = 0; t < 4; t++) {
                    reservers.add(threads.submit(() -> {
                        start.await();
                        for (int i = 0; i < 200; i++) {
                            try {
                                capacity.reserve(generation);
                            } catch (InvocationQuotaExceededException closed) {
                                return null;
                            }
                        }
                        return null;
                    }));
                }
                start.await();
                capacity.close();
                for (Future<?> reserver : reservers) reserver.get(5, TimeUnit.SECONDS);
            } finally {
                threads.shutdownNow();
            }

            assertThat(capacity.retainedWaiters()).as("round %d", round).isZero();
            assertThat(capacity.reservedGlobally()).as("round %d", round).isZero();
        }
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
