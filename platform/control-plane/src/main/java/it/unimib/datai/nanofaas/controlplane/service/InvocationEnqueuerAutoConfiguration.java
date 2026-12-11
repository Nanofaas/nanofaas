package it.unimib.datai.nanofaas.controlplane.service;

import it.unimib.datai.nanofaas.controlplaneapi.service.InvocationEnqueuer;
import it.unimib.datai.nanofaas.controlplaneapi.service.RetryScheduler;
import it.unimib.datai.nanofaas.controlplane.capacity.FunctionCapacityRegistry;
import it.unimib.datai.nanofaas.controlplane.scheduler.BoundedSchedulerExecutors;
import it.unimib.datai.nanofaas.controlplaneapi.scheduler.SchedulerExecutors;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigureOrder;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;

/**
 * The core fallback {@link InvocationEnqueuer}, used when no queue module is loaded.
 *
 * <p>This lives in an auto-configuration at the lowest precedence rather than in a
 * component-scanned {@code @Configuration} for one reason: {@code @ConditionalOnMissingBean}
 * only sees what is already registered when it is evaluated, and component-scanned
 * configurations are processed BEFORE any auto-configuration. The queue modules publish their
 * enqueuers from {@code @AutoConfiguration} classes, so the condition never saw them and both
 * beans were registered in every queue profile — harmless only because each module also marks
 * its own {@code @Primary}. A future module that forgot that annotation would have failed the
 * context with {@code NoUniqueBeanDefinitionException}, and meanwhile every queue profile
 * carried a dead retry pool with a destroy method.
 *
 * <p>It also publishes the default {@link SchedulerExecutors} ({@link BoundedSchedulerExecutors}),
 * the core service that creates the bounded executors scheduler-owned components use, for the
 * same reason: a module that publishes its own wins, and without one the core still has it.
 *
 * <p>Ordering last, rather than naming the known modules in {@code afterName}, keeps this
 * general: a queue module added later needs no change here.
 */
@AutoConfiguration
@AutoConfigureOrder(Ordered.LOWEST_PRECEDENCE)
public class InvocationEnqueuerAutoConfiguration {

    private static final int RETRY_POOL_CORE_SIZE = 2;
    private static final int RETRY_POOL_MAX_SIZE = 8;
    private static final int RETRY_POOL_QUEUE_CAPACITY = 256;

    /** No initial queue or async capability when a provider only offers retries. */
    @Bean
    @ConditionalOnMissingBean(InvocationEnqueuer.class)
    InvocationEnqueuer invocationAdmission() { return NoOpInvocationEnqueuer.INSTANCE; }

    /**
     * The default pool factory for scheduler-owned executors, also without any module selected.
     * Ordered last like the rest of this class, so a module that publishes its own wins.
     */
    @Bean
    @ConditionalOnMissingBean(SchedulerExecutors.class)
    SchedulerExecutors schedulerExecutors() { return new BoundedSchedulerExecutors(); }

    /**
     * Resolve dispatch lazily: the completion handler itself consumes RetryScheduler.
     * A real queue retry provider suppresses this bean, so no dead retry pool is created.
     */
    @Bean(destroyMethod = "shutdown")
    @ConditionalOnMissingBean(RetryScheduler.class)
    ExecutorBackedInvocationEnqueuer invocationEnqueuer(ObjectProvider<ExecutionCompletionHandler> completionHandler,
                                                       FunctionCapacityRegistry capacityRegistry,
                                                       it.unimib.datai.nanofaas.controlplane.execution.ExecutionStore executions,
                                                       SchedulerExecutors schedulerExecutors) {
        var timer = new java.util.concurrent.ScheduledThreadPoolExecutor(1,
                Thread.ofPlatform().daemon(true).name("nanofaas-core-retry-timer").factory());
        timer.setRemoveOnCancelPolicy(true);
        timer.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        return new ExecutorBackedInvocationEnqueuer(
                task -> completionHandler.getObject().dispatch(task),
                capacityRegistry,
                schedulerExecutors.newBoundedExecutor(
                        "nanofaas-core-retry", RETRY_POOL_CORE_SIZE, RETRY_POOL_MAX_SIZE, RETRY_POOL_QUEUE_CAPACITY),
                timer, RETRY_POOL_MAX_SIZE + RETRY_POOL_QUEUE_CAPACITY, java.time.Clock.systemUTC(), executions);
    }
}
