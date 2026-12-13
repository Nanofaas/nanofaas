package it.unimib.datai.nanofaas.controlplane.execution;

import com.github.benmanes.caffeine.cache.Scheduler;
import com.github.benmanes.caffeine.cache.Ticker;
import io.micrometer.core.instrument.MeterRegistry;
import io.netty.util.HashedWheelTimer;
import it.unimib.datai.nanofaas.controlplane.config.ExecutionStoreProperties;
import org.springframework.aot.hint.annotation.RegisterReflectionForBinding;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.actuate.info.InfoContributor;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Owns cache expiry timers, including physical removal of cancelled deadlines, and the
 * explicit construction of the execution-ownership beans from the mandatory
 * {@code :execution-runtime} library: {@link ExecutionStore} and {@link IdempotencyStore}
 * carry no {@code @Component}/{@code @Autowired} themselves, since that library must not
 * depend on Spring.
 */
@Configuration(proxyBeanMethods = false)
@RegisterReflectionForBinding(ExecutionStoreProperties.class)
public class ExecutionExpiryConfiguration {
    @Bean(name = "executionExpiryExecutor", destroyMethod = "shutdownNow")
    public ScheduledThreadPoolExecutor executionExpiryExecutor() {
        var executor = new ScheduledThreadPoolExecutor(1, task -> {
            var thread = new Thread(task, "execution-expiry");
            thread.setDaemon(true);
            return thread;
        });
        executor.setRemoveOnCancelPolicy(true);
        executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        executor.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
        return executor;
    }

    @Bean("executionExpiryScheduler")
    public Scheduler executionExpiryScheduler(
            @Qualifier("executionExpiryExecutor") ScheduledThreadPoolExecutor executor) {
        // The returned Future is the actual scheduled task, unlike systemScheduler's
        // CompletableFuture wrapping a delayed submission. Caffeine cancellation must
        // remove that submission immediately rather than retain it until maxLifetime.
        // The timer only submits maintenance to Caffeine's executor; it does not run it.
        return Scheduler.forScheduledExecutorService(executor);
    }

    /**
     * Runs the execution caches' maintenance and removal notifications: one thread, handed work
     * without a lock.
     *
     * <p>Not the common pool: every write hands Caffeine a maintenance run, and at a few writes
     * per invocation the common pool's workers were woken and parked thousands of times a second,
     * about 0.75 of a core and the system time of every submitting thread, the scheduler's
     * included. Not the expiry executor either: Caffeine submits while holding the cache's
     * eviction lock, and that executor's queue lock made the submitting event loops wait and the
     * maintenance wait on them (docs/experiments/cache-maintenance-2026-11).</p>
     */
    @Bean(name = "executionCacheMaintenance", destroyMethod = "shutdownNow")
    public ForkJoinPool executionCacheMaintenance() {
        return new ForkJoinPool(1, pool -> {
            var thread = ForkJoinPool.defaultForkJoinWorkerThreadFactory.newThread(pool);
            thread.setName("execution-cache-maintenance");
            return thread;
        }, null, false);
    }

    /**
     * Bounds each dispatch attempt by its function's timeout. A timer wheel: arming and
     * cancelling a deadline only queues it, and the one thread wakes every 10 ms, so a deadline
     * fires up to 10 ms late. Not {@code CompletableFuture.orTimeout}, which on JDK 25 arms the
     * common pool's delay scheduler: arming and cancelling a timer there for every attempt cost
     * about 0.15 of a core at 25,000 attempts per second (docs/experiments/cache-maintenance-2026-11).
     */
    // Spring AOT registers stop() on the declared return type for native shutdown.
    @Bean(name = "attemptDeadlines", destroyMethod = "stop")
    public HashedWheelTimer attemptDeadlines() {
        return new HashedWheelTimer(Thread.ofPlatform().name("attempt-deadlines").daemon().factory(),
                10, TimeUnit.MILLISECONDS);
    }

    /**
     * Binds {@code nanofaas.execution-store} straight into the runtime record; every default and
     * validation lives in its compact constructor.
     */
    @Bean
    public ExecutionStoreProperties executionStoreProperties(Environment environment) {
        return Binder.get(environment).bindOrCreate(
                "nanofaas.execution-store", ExecutionStoreProperties.class);
    }

    /**
     * The normalized max-lifetime, as a plain value: registration refuses a function whose attempts
     * cannot finish inside it, and the registry may not depend on this configuration's types.
     */
    @Bean("executionMaxLifetime")
    public Duration executionMaxLifetime(ExecutionStoreProperties properties) {
        return properties.maxLifetime();
    }

    /** Report the normalized retention values that the stores actually use. */
    @Bean
    public InfoContributor executionStoreInfoContributor(ExecutionStoreProperties properties) {
        return builder -> builder.withDetail("executionStore", Map.of(
                "ttl", properties.ttl().toString(),
                "syncTtl", properties.syncTtl().toString(),
                "maxLifetime", properties.maxLifetime().toString()));
    }

    /**
     * Explicit construction: {@link ExecutionStore} carries no Spring annotations of its own. It
     * builds the owner of its terminal transition from the key store it is given.
     */
    @Bean
    public ExecutionStore executionStore(ExecutionStoreProperties properties, MeterRegistry registry,
            @Qualifier("executionExpiryScheduler") Scheduler scheduler,
            @Qualifier("executionCacheMaintenance") ForkJoinPool maintenance,
            IdempotencyStore idempotencyStore) {
        return new ExecutionStore(properties, registry, scheduler, Ticker.systemTicker(), maintenance,
                idempotencyStore);
    }

    /**
     * Explicit construction: {@link IdempotencyStore} carries no Spring annotations of its own.
     * {@code destroyMethod = "clear"} preserves exactly the shutdown contract its former
     * {@code @PreDestroy} gave it — draining the store and returning every reserved slot.
     */
    @Bean(destroyMethod = "clear")
    public IdempotencyStore idempotencyStore(ExecutionStoreProperties properties, MeterRegistry registry,
            @Qualifier("executionExpiryScheduler") Scheduler scheduler,
            @Qualifier("executionCacheMaintenance") ForkJoinPool maintenance) {
        return new IdempotencyStore(properties, registry, scheduler, Ticker.systemTicker(), maintenance);
    }
}
