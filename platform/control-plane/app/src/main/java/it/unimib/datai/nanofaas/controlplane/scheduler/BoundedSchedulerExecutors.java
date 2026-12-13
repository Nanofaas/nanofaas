package it.unimib.datai.nanofaas.controlplane.scheduler;

import it.unimib.datai.nanofaas.controlplaneapi.scheduler.SchedulerExecutors;
import org.slf4j.Logger;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** The core's {@link SchedulerExecutors}: bounded daemon pools with an abort policy. */
public final class BoundedSchedulerExecutors implements SchedulerExecutors {

    /**
     * {@link ThreadPoolExecutor.AbortPolicy} rather than caller-runs: the caller here is
     * frequently a previous task's own completion callback, and running inline would let a long
     * chain of immediately-resolving retries recurse the call stack instead of handing each
     * attempt to a fresh loop iteration on a worker thread.
     */
    @Override
    public ExecutorService newBoundedExecutor(String threadNamePrefix,
                                              int corePoolSize,
                                              int maxPoolSize,
                                              int queueCapacity) {
        AtomicInteger counter = new AtomicInteger();
        ThreadFactory factory = runnable -> {
            Thread t = new Thread(runnable, threadNamePrefix + "-" + counter.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
        return new ThreadPoolExecutor(
                corePoolSize,
                maxPoolSize,
                60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queueCapacity),
                factory,
                new ThreadPoolExecutor.AbortPolicy());
    }

    @Override
    public void shutdown(ExecutorService executor, Logger log, String componentName) {
        if (executor == null) {
            return;
        }
        log.info("{} stopping...", componentName);
        executor.shutdown();
        try {
            if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
                log.warn("{} did not terminate in time, forcing shutdown", componentName);
                executor.shutdownNow();
            }
        } catch (InterruptedException _) {
            log.warn("{} shutdown interrupted", componentName);
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
        log.info("{} stopped", componentName);
    }
}
