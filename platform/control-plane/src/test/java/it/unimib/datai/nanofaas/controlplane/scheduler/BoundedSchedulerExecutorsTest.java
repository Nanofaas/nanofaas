package it.unimib.datai.nanofaas.controlplane.scheduler;

import it.unimib.datai.nanofaas.controlplaneapi.scheduler.SchedulerExecutors;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BoundedSchedulerExecutorsTest {
    private final SchedulerExecutors executors = new BoundedSchedulerExecutors();

    @Test
    void workerThreadsAreNamedAfterThePrefixAndAreDaemons() throws Exception {
        var executor = executors.newBoundedExecutor("test-pool", 1, 1, 1);
        try {
            Thread worker = CompletableFuture.supplyAsync(Thread::currentThread, executor).get(5, TimeUnit.SECONDS);
            assertThat(worker.getName()).isEqualTo("test-pool-1");
            assertThat(worker.isDaemon()).isTrue();
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void aSaturatedPoolRejectsInsteadOfRunningOnTheCaller() throws Exception {
        var executor = executors.newBoundedExecutor("saturated", 1, 1, 1);
        var running = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try {
            executor.execute(() -> {
                running.countDown();
                awaitQuietly(release);
            });
            assertThat(running.await(5, TimeUnit.SECONDS)).isTrue();
            executor.execute(() -> awaitQuietly(release)); // fills the one queue slot

            assertThatThrownBy(() -> executor.execute(() -> { }))
                    .isInstanceOf(RejectedExecutionException.class);
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void shutdownTerminatesThePool() {
        var executor = executors.newBoundedExecutor("stopping", 1, 1, 1);
        executor.execute(() -> { });

        executors.shutdown(executor, LoggerFactory.getLogger(getClass()), "stopping");

        assertThat(executor.isTerminated()).isTrue();
    }

    @Test
    void shutdownToleratesANullExecutor() {
        assertThatCode(() -> executors.shutdown(null, LoggerFactory.getLogger(getClass()), "absent"))
                .doesNotThrowAnyException();
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }
}
