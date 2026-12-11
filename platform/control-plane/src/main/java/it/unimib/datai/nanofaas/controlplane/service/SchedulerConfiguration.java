package it.unimib.datai.nanofaas.controlplane.service;

import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.controlplaneapi.capacity.CapacityView;
import it.unimib.datai.nanofaas.controlplaneapi.capacity.DispatchCapacity;
import it.unimib.datai.nanofaas.executionruntimeapi.DispatchOwnership;
import it.unimib.datai.nanofaas.executionruntimeapi.FunctionGeneration;
import it.unimib.datai.nanofaas.controlplane.config.SchedulerProperties;
import it.unimib.datai.nanofaas.controlplaneapi.registry.FunctionRegistrationListener;
import it.unimib.datai.nanofaas.controlplaneapi.scheduler.InvocationDispatch;
import it.unimib.datai.nanofaas.executionruntimeapi.InvocationTask;
import it.unimib.datai.nanofaas.controlplaneapi.scheduler.QueueLifecycle;
import it.unimib.datai.nanofaas.executionruntimeapi.SchedulerControl;
import it.unimib.datai.nanofaas.executionruntimeapi.SchedulingStrategy;
import it.unimib.datai.nanofaas.executionruntimeapi.SchedulingTicket;
import it.unimib.datai.nanofaas.controlplane.service.EngineInvocationEnqueuer.AdmissionProfile;
import it.unimib.datai.nanofaas.execution.EngineDispatch;
import it.unimib.datai.nanofaas.execution.EngineReadiness;
import it.unimib.datai.nanofaas.execution.PendingWorkStore;
import it.unimib.datai.nanofaas.execution.SchedulerEngine;
import it.unimib.datai.nanofaas.execution.StrategyRegistry;
import it.unimib.datai.nanofaas.execution.admission.SyncQueueAdmissionController;
import it.unimib.datai.nanofaas.execution.admission.WaitEstimator;
import it.unimib.datai.nanofaas.syncqueueapi.SyncQueueAdmissionMetrics;
import it.unimib.datai.nanofaas.syncqueueapi.SyncQueueConfigSource;
import it.unimib.datai.nanofaas.syncqueueapi.SyncQueueDepth;
import it.unimib.datai.nanofaas.syncqueueapi.SyncQueueEngineSettings;
import it.unimib.datai.nanofaas.controlplaneapi.capacity.WorkloadCapacityController;
import it.unimib.datai.nanofaas.controlplane.metrics.WorkloadMetricsBinder;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfigureAfter;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Composes both scheduling strategies (or however many are on the classpath) around ONE
 * {@link SchedulerEngine}, ONE {@link SchedulerControl} and ONE Spring lifecycle, shared by the
 * async-queue and sync-queue modules rather than one scheduler per module.
 *
 * <p>Activates only when at least one {@link SchedulingStrategy} bean exists — i.e. only when a
 * queue module is on the classpath. With none, the core's own {@code InvocationEnqueuerAutoConfiguration}
 * fallback (a direct, non-queued {@code InvocationEnqueuer}) is untouched, matching the existing
 * "no queue module" / {@code direct} admission profile.
 *
 * <p>Ordered after the queue modules' own auto-configurations (by class name, since core cannot
 * depend on either module) so {@link StrategyRegistry} sees every strategy factory they publish.
 */
@AutoConfiguration
@AutoConfigureAfter(name = {
        "it.unimib.datai.nanofaas.modules.asyncqueue.AsyncQueueConfiguration",
        "it.unimib.datai.nanofaas.modules.syncqueue.SyncQueueConfiguration"
})
@ConditionalOnBean(SchedulingStrategy.class)
@EnableConfigurationProperties(SchedulerProperties.class)
public class SchedulerConfiguration {

    private static final Logger log = LoggerFactory.getLogger(SchedulerConfiguration.class);
    private static final String PER_FUNCTION_STRATEGY = "per-function";

    /**
     * A generous engine-wide safety net for profiles where no single global admission cap ever
     * existed (async-only and both-modules default to {@link AdmissionProfile#FUNCTION_QUEUE},
     * which previously had only PER-FUNCTION caps — see {@link SchedulerEngine#enqueue(it.unimib.datai.nanofaas.execution.PendingEntry, int)}). When the
     * active profile is {@link AdmissionProfile#SYNC_QUEUE} this is overridden by the sync
     * module's own {@code sync-queue.max-depth}, preserving that cap exactly.
     *
     * <p>Under {@code FUNCTION_QUEUE} it is the only GLOBAL cap, and it is deliberately loose
     * enough to be unreachable with the shipped defaults rather than tuned to them: the binding
     * limit there is the per-function one, {@code nanofaas.defaults.queueSize}
     * ({@code application.yml}: 100), applied by the engine per function. Reaching
     * 10 000 pending entries therefore takes on the order of a hundred functions saturated at
     * once — so this constant is a backstop against an unbounded store, not a policy knob, and
     * nothing derives it from {@code queueSize} or from a configured function count. Two edits
     * would make it bind: raising the default {@code queueSize} by two orders of magnitude, or
     * the deployment's own function count reaching that order. Neither is a reason to change it;
     * both are why it is this high and why it is named here.</p>
     */
    private static final int DEFAULT_MAX_PENDING = 10_000;

    @Bean
    public StrategyRegistry strategyRegistry(List<SchedulingStrategy> strategies) {
        return new StrategyRegistry(strategies);
    }

    @Bean
    public AdmissionProfile admissionProfile(Environment env, StrategyRegistry strategies) {
        String explicit = env.getProperty("nanofaas.admission.profile");
        if (explicit != null && !explicit.isBlank()) {
            return AdmissionProfile.valueOf(
                    explicit.trim().toUpperCase(Locale.ROOT).replace('-', '_'));
        }
        List<String> ids = strategies.ids();
        if (ids.contains(PER_FUNCTION_STRATEGY)) {
            return AdmissionProfile.FUNCTION_QUEUE;
        }
        if (ids.contains("shared-queue")) {
            return AdmissionProfile.SYNC_QUEUE;
        }
        return AdmissionProfile.DIRECT;
    }

    @Bean
    public boolean asyncInvocationEnabled(Environment env, AdmissionProfile profile) {
        String explicit = env.getProperty("nanofaas.invocation.async-enabled");
        if (explicit != null && !explicit.isBlank()) {
            return Boolean.parseBoolean(explicit.trim());
        }
        return profile == AdmissionProfile.FUNCTION_QUEUE;
    }

    private static String resolveInitialStrategy(SchedulerProperties props, StrategyRegistry strategies) {
        if (props.strategy() != null && !props.strategy().isBlank()) {
            return props.strategy();
        }
        List<String> ids = strategies.ids();
        return ids.contains(PER_FUNCTION_STRATEGY) ? PER_FUNCTION_STRATEGY : ids.get(0);
    }

    /** Shared ticket admission order across every strategy and both admission fronts. */
    @Bean
    public java.util.function.LongSupplier schedulerTicketSequence() {
        AtomicLong counter = new AtomicLong();
        return counter::incrementAndGet;
    }

    @Bean
    public PendingWorkStore pendingWorkStore(AdmissionProfile profile,
            ObjectProvider<SyncQueueEngineSettings> syncSettings) {
        SyncQueueEngineSettings configured = syncSettings.getIfAvailable();
        int maxPending = profile == AdmissionProfile.SYNC_QUEUE && configured != null
                ? configured.maxDepth()
                : DEFAULT_MAX_PENDING;
        return new PendingWorkStore(maxPending);
    }

    @Bean
    @ConditionalOnBean(SyncQueueEngineSettings.class)
    SyncQueueDepth syncQueueDepth(PendingWorkStore store, AdmissionProfile profile) {
        return new SyncQueueDepth() {
            @Override
            public int total() {
                return profile == AdmissionProfile.SYNC_QUEUE ? store.reservedCount() : 0;
            }

            @Override
            public int forFunction(String functionName) {
                return profile == AdmissionProfile.SYNC_QUEUE ? store.reservedCount(functionName) : 0;
            }
        };
    }

    @Bean
    @ConditionalOnBean(SyncQueueEngineSettings.class)
    WaitEstimator syncQueueWaitEstimator(SyncQueueEngineSettings settings) {
        return new WaitEstimator(settings.throughputWindow(), settings.perFunctionMinSamples());
    }

    @Bean
    @ConditionalOnBean(SyncQueueEngineSettings.class)
    SyncQueueAdmissionController syncQueueAdmissionController(SyncQueueConfigSource configSource,
            SyncQueueEngineSettings settings, WaitEstimator estimator) {
        return new SyncQueueAdmissionController(configSource, settings.maxDepth(), estimator);
    }

    @Bean(destroyMethod = "shutdown")
    @ConditionalOnBean(SyncQueueEngineSettings.class)
    @SuppressWarnings("FutureReturnValueIgnored")
    ScheduledExecutorService syncQueueEstimatorMaintenance(WaitEstimator estimator) {
        var executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "nanofaas-sync-queue-estimator-maintenance");
            thread.setDaemon(true);
            return thread;
        });
        executor.scheduleWithFixedDelay(() -> estimator.maintain(Instant.now()),
                500L, 500L, TimeUnit.MILLISECONDS);
        return executor;
    }

    @Bean
    @Primary
    @ConditionalOnBean(SyncQueueEngineSettings.class)
    EngineSyncQueueGateway engineSyncQueueGateway(SyncQueueConfigSource configSource,
            SyncQueueAdmissionController controller, WaitEstimator estimator,
            ObjectProvider<SchedulerEngine> engine, PendingWorkStore store, DispatchCapacity capacity,
            LongSupplier sequence, AdmissionProfile profile, SyncQueueAdmissionMetrics metrics) {
        return new EngineSyncQueueGateway(configSource, controller, estimator, engine, store, capacity,
                sequence, profile, metrics::admitted, metrics::rejected);
    }

    /**
     * Called inside the engine gate (it is the {@code runnable} predicate passed to
     * {@code SchedulingIndex.select}). {@code capacityRegistry.state(name)} reads the state the
     * registry published, without its per-function {@code ReentrantLock}, so a selection never
     * waits on an admission or a release of the same function.
     *
     * <p>Capacity listeners must run after releasing {@code entry.lock}: calling the engine
     * while holding that lock would invert the order and could deadlock selection. The
     * registry's only path back into the engine is the capacity listener
     * {@link #schedulerEngine} registers, and {@code FunctionCapacityRegistry.setEffectiveConcurrency}
     * fires it after releasing the entry lock. Do not add an engine-reachable callback that runs
     * inside {@code entry.lock} without re-deriving this argument.
     */
    @Bean
    public EngineReadiness engineReadiness(DispatchCapacity capacityRegistry) {
        return generation -> {
            if (generation == null) {
                return false;
            }
            CapacityView state = capacityRegistry.state(generation.functionName());
            return state != null && generation.equals(state.generation()) && state.canDispatch();
        };
    }

    /**
     * The engine-backed {@code WorkloadMetricsSource}. Autoscaler and the concurrency governor
     * both gate their own startup on a bean of this type
     * ({@code @ConditionalOnBean(WorkloadMetricsSource.class)}); without it both are silently
     * disabled — the 2026-08-29 incident {@code AutoscalerConfigurationTest} documents. A genuine
     * source is always present whenever this configuration activates.
     */
    @Bean
    public EngineWorkloadMetricsSource schedulerWorkloadMetricsSource(SchedulerEngine engine,
            DispatchCapacity capacityRegistry) {
        return new EngineWorkloadMetricsSource(engine, capacityRegistry);
    }

    @Bean
    public WorkloadMetricsBinder schedulerWorkloadMetricsBinder(MeterRegistry registry,
            EngineWorkloadMetricsSource source) {
        return new WorkloadMetricsBinder(registry, source);
    }

    /** Bound to the real engine once it exists (see {@link #schedulerEngine}), breaking the
     * constructor cycle between the engine and its own dispatch adapter. */
    @Bean
    public WakeHandle schedulerWakeHandle() {
        return new WakeHandle();
    }

    @Bean
    public EngineDispatch engineDispatch(DispatchCapacity capacityRegistry,
            InvocationDispatch invocationService,
            QueueLifecycle queueLifecycle,
            ObjectProvider<EngineSyncQueueGateway> syncGateway,
            AdmissionProfile profile,
            WakeHandle wakeHandle) {
        // Resolved once, not per dispatch: ObjectProvider.getIfAvailable() re-runs the bean lookup
        // on every call. Outside SYNC_QUEUE the gateway never admits, so it can have no sync-origin
        // ticket to settle.
        EngineSyncQueueGateway gateway = profile == AdmissionProfile.SYNC_QUEUE ? syncGateway.getIfAvailable() : null;
        return new EngineTransport(capacityRegistry, invocationService, queueLifecycle, wakeHandle,
                gateway);
    }

    @Bean(destroyMethod = "dispose")
    public SchedulerEngine schedulerEngine(PendingWorkStore store, StrategyRegistry strategies,
            SchedulerProperties props, DispatchCapacity capacityRegistry,
            EngineDispatch dispatch, EngineReadiness readiness, WakeHandle wakeHandle,
            MeterRegistry registry, QueueLifecycle queueLifecycle) {
        String initial = resolveInitialStrategy(props, strategies);
        SchedulerEngine engine = new SchedulerEngine(store, strategies, initial, dispatch, readiness,
                generation -> generation.equals(capacityRegistry.activeGeneration(generation.functionName())),
                Clock.systemUTC(), System::nanoTime);
        wakeHandle.bind(engine::signal);
        queueLifecycle.onExecutionGone((functionName, executionId) -> engine.removeExecution(executionId));
        // signal() path 2/2: a released or raised capacity ceiling wakes the engine so a
        // generation the last pass found blocked is re-examined without waiting out the park
        // safety bound. Path 1/2 is EngineTransport.tryAcquire's onReleased callback below.
        capacityRegistry.addCapacityListener(functionName -> engine.signal());
        registerSwitchObservability(registry, strategies, engine);
        return engine;
    }

    /**
     * Two gauges (one per built-in strategy, so cardinality is bounded by the artefact's own
     * {@link StrategyRegistry}, never by execution/ticket/generation identity) plus one bounded
     * switch-outcome counter and a switch-duration timer. Registered once, at composition time —
     * not per switch — since {@code Gauge} is pull-based and {@code Counter}/{@code Timer}
     * lookups by the same id are idempotent.
     *
     * <p>The switch observer runs after {@link SchedulerEngine#switchTo}'s own linearization
     * point and cannot affect its outcome (see {@code SchedulerEngine.switchTo}'s own
     * javadoc): a throwing observer is caught inside the
     * engine itself, never here.
     */
    private static void registerSwitchObservability(MeterRegistry registry, StrategyRegistry strategies,
            SchedulerEngine engine) {
        for (String id : strategies.ids()) {
            Gauge.builder("scheduler_active", engine,
                            candidate -> candidate.snapshot().strategy().equals(id) ? 1 : 0)
                    .tag("strategy", id)
                    .register(registry);
        }
        Timer switchDuration = Timer.builder("scheduler_switch_duration").register(registry);
        engine.setSwitchObserver((strategy, outcome, durationNanos) -> {
            Counter.builder("scheduler_switch_total")
                    .tag("outcome", outcome.name().toLowerCase(Locale.ROOT))
                    .register(registry)
                    .increment();
            switchDuration.record(durationNanos, TimeUnit.NANOSECONDS);
        });
    }

    @Bean
    public SchedulerLifecycleAdapter schedulerLifecycleAdapter(SchedulerEngine engine) {
        return new SchedulerLifecycleAdapter(engine);
    }

    // No separate SchedulerControl bean: SchedulerEngine already implements it, and a second
    // bean method returning the same instance under that interface type would duplicate it in
    // any getBeansOfType(SchedulerControl.class) lookup (as it did for InvocationEnqueuer above).

    /** The governor's capacity knob (P06); exactly one bean regardless of which queue modules
     * are on the classpath — both used to publish their own. */
    @Bean
    public WorkloadCapacityController schedulerWorkloadCapacityController(DispatchCapacity capacityRegistry) {
        return capacityRegistry::setEffectiveConcurrency;
    }

    /**
     * The generation-registration listener: capacity is registered/removed for every
     * function so {@link EngineInvocationEnqueuer}/{@link EngineSyncQueueGateway} can
     * resolve an active {@link FunctionGeneration} at admission time.
     *
     * <p>{@code onRemove} also drains this function's pending, undispatched
     * engine tickets through {@link SchedulerEngine#removeAllFor}, terminating a
     * queued caller as {@code ExecutionState.ERROR}/{@code FUNCTION_REMOVED} rather than leaving
     * it to hang to its own timeout.
     *
     * <p>The drain is {@link SchedulerEngine#removeAllFor}, not a direct
     * {@code PendingWorkStore.snapshotPending()} scan from this listener. {@code PendingWorkStore}
     * documents that it does not lock internally — the engine serializes every operation on it —
     * and this listener runs on the request thread serving the removal HTTP call while the
     * engine's own worker mutates the same store concurrently; reading it directly here could
     * throw a {@code ConcurrentModificationException} out of the snapshot or silently miss
     * entries. {@code removeAllFor} does the
     * whole scan-and-remove under the engine's own gate, the same requirement every other access
     * to that store already observes.
     *
     * <p>Capacity is retired <em>before</em> the drain, not after. The engine checks a ticket's
     * generation against {@code capacityRegistry.activeGeneration} under its gate at admission,
     * and the drain takes that same gate, so an admission ordered before the drain is drained and
     * one ordered after it is refused. Draining first would leave the generation active for the
     * whole drain window, letting a concurrent admission insert a ticket the scan has already
     * passed.
     *
     * <p>It also owns the per-function {@link WorkloadMetricsBinder} meter lifecycle, and is the
     * sole place that registers the engine's drain listener — once, here, never in a strategy.
     *
     * <p>Meters register at {@code onRegister} like every other per-function resource, but do
     * NOT come down at {@code onRemove}: a generation's meters (queue depth, in-flight,
     * dispatchable backlog) are still meaningful while a physically active attempt is still
     * draining under the retired generation's lease, and removing them early would blind that
     * drain rather than document it. Instead {@code onRemove} calls
     * {@link SchedulerEngine#markDraining}, and the drain listener registered below fires the
     * first time this function's reservations reach zero. {@code onRegister} calls
     * {@link SchedulerEngine#clearDraining} first, so a function removed and re-registered before
     * the old generation finished draining does not have the new generation's freshly
     * (re-)registered meters torn down by the old generation's belated zero-crossing.
     */
    @Bean
    public FunctionRegistrationListener schedulerCapacityGenerationListener(DispatchCapacity capacityRegistry,
            SchedulerEngine engine,
            ObjectProvider<EngineSyncQueueGateway> syncGateway,
            WorkloadMetricsBinder metricsBinder) {
        engine.addDrainListener(functionName -> {
            metricsBinder.removeFunction(functionName);
            log.debug("Removed per-function meters for {} after its retired generation drained", functionName);
        });
        return new FunctionRegistrationListener() {
            @Override
            public void onRegister(FunctionSpec spec) {
                engine.clearDraining(spec.name());
                capacityRegistry.register(spec.name(), spec.concurrency());
                metricsBinder.registerFunction(spec.name());
            }

            @Override
            public void onRemove(String functionName) {
                // Retire capacity BEFORE draining — see the javadoc above for why the reverse
                // order reopens the exact race C2 exists to close.
                capacityRegistry.remove(functionName);
                engine.removeAllFor(functionName);
                // Meters come down once every reservation this function holds has settled, not
                // here — see this method's own javadoc.
                engine.markDraining(functionName);
                EngineSyncQueueGateway gateway = syncGateway.getIfAvailable();
                if (gateway != null) {
                    gateway.functionRemoved(functionName);
                }
            }
        };
    }

    @Bean
    public EngineInvocationEnqueuer engineInvocationEnqueuer(ObjectProvider<SchedulerEngine> engine,
            DispatchCapacity capacityRegistry,
            java.util.function.LongSupplier sequence,
            AdmissionProfile profile,
            boolean asyncInvocationEnabled,
            ObjectProvider<EngineSyncQueueGateway> syncGateway, it.unimib.datai.nanofaas.controlplane.execution.ExecutionStore executions) {
        return new EngineInvocationEnqueuer(engine, capacityRegistry, sequence, profile,
                asyncInvocationEnabled, syncGateway, java.time.Clock.systemUTC(), executions);
    }

    /** Mutable indirection so {@link EngineDispatch} can be built before the engine exists. */
    static final class WakeHandle implements Runnable {
        private volatile Runnable delegate = () -> { }; // NOSONAR (java:S3077): thread-safe or immutable value replaced wholesale

        void bind(Runnable delegate) {
            this.delegate = Objects.requireNonNull(delegate, "delegate must not be null");
        }

        @Override
        public void run() {
            delegate.run();
        }
    }

    /**
     * The engine's transport: capacity acquisition, dispatch and the three lifecycle events it
     * reports back through {@link QueueLifecycle}. Also (path 1/2 of {@code signal()}) the place
     * a released capacity slot wakes the engine.
     */
    private record EngineTransport(DispatchCapacity capacityRegistry,
                                   InvocationDispatch invocationService,
                                   QueueLifecycle queueLifecycle,
                                   WakeHandle wake,
                                   EngineSyncQueueGateway syncGateway)
            implements EngineDispatch {

        @Override
        public DispatchOwnership tryAcquire(SchedulingTicket ticket) {
            return capacityRegistry.tryAcquireLease(ticket.generation(), wake);
        }

        /** Settled exactly at the engine's own {@code finishSubmit} boundary, whatever the outcome. */
        @Override
        public void submit(InvocationTask task) {
            try {
                invocationService.dispatch(task);
            } catch (RuntimeException | Error other) { // NOSONAR (java:S1181): owned resources must be released or failed on an Error too
                settle(task);
                throw other;
            }
            settle(task);
        }

        /** Feeds the sync wait estimator. {@code syncGateway} is non-null only in the immutable
         * SYNC_QUEUE profile, where every engine ticket is sync-origin; runtime deactivation does
         * not change that, so queued work and retries keep feeding it while they drain. */
        private void settle(InvocationTask task) {
            if (syncGateway != null) {
                syncGateway.recordDispatched(task.functionName(), Instant.now());
            }
        }

        @Override
        public void expired(InvocationTask task) {
            queueLifecycle.expired(task);
        }

        @Override
        public void removed(InvocationTask task) {
            queueLifecycle.removed(task);
        }

        @Override
        public void rejected(InvocationTask task, Throwable failure) {
            queueLifecycle.rejected(task, failure);
        }
    }
}
