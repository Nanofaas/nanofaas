package it.unimib.datai.nanofaas.controlplaneapi.scheduler;

import org.slf4j.Logger;

import java.util.concurrent.ExecutorService;

/** Creates and stops the bounded worker pools that schedulers own. The core publishes the default. */
public interface SchedulerExecutors {

    /**
     * A fixed-resource pool for work that must never grow unbounded: {@code corePoolSize}
     * threads, growing to {@code maxPoolSize} only once the {@code queueCapacity}-deep work
     * queue backs up, and rejecting submissions beyond that with a
     * {@link java.util.concurrent.RejectedExecutionException} instead of running the task on the
     * caller's own thread. Worker threads are daemons named {@code threadNamePrefix-<n>}.
     */
    ExecutorService newBoundedExecutor(String threadNamePrefix, int corePoolSize, int maxPoolSize, int queueCapacity);

    /** Stops {@code executor}, waiting a bounded time before forcing it; a {@code null} executor is ignored. */
    void shutdown(ExecutorService executor, Logger log, String componentName);
}
