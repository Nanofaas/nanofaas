package it.unimib.datai.nanofaas.controlplane.service;

import it.unimib.datai.nanofaas.controlplaneapi.service.RetryScheduler;
import it.unimib.datai.nanofaas.executionruntimeapi.InvocationKind;
import it.unimib.datai.nanofaas.executionruntimeapi.InvocationTask;
import it.unimib.datai.nanofaas.executionruntimeapi.SchedulingStrategy;
import it.unimib.datai.nanofaas.controlplane.capacity.FunctionCapacityRegistry;
import it.unimib.datai.nanofaas.controlplane.dispatch.DispatchFixtures;
import it.unimib.datai.nanofaas.controlplane.execution.ExecutionFixtures;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import it.unimib.datai.nanofaas.common.model.*;
import it.unimib.datai.nanofaas.controlplane.capacity.*;
import it.unimib.datai.nanofaas.controlplane.config.ExecutionStoreProperties;
import it.unimib.datai.nanofaas.controlplane.config.RetryProperties;
import it.unimib.datai.nanofaas.controlplane.dispatch.*;
import it.unimib.datai.nanofaas.controlplane.execution.*;
import it.unimib.datai.nanofaas.syncqueueapi.SyncQueueConfigSource;
import it.unimib.datai.nanofaas.scheduler.EngineDispatch;
import it.unimib.datai.nanofaas.scheduler.PendingWorkStore;
import it.unimib.datai.nanofaas.scheduler.SchedulerEngine;
import it.unimib.datai.nanofaas.scheduler.StrategyRegistry;
import it.unimib.datai.nanofaas.execution.admission.*;
import okhttp3.mockwebserver.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Real HTTP, facade, coordinator and admission owners, driven without scheduler sleeps. */
class RetryBackoffIntegrationTest {
    private static final Instant NOW = Instant.parse("2026-09-24T12:00:00Z");

    static Stream<String> profiles() {
        var profiles = new ArrayList<>(List.of("direct"));
        for (String name : List.of("it.unimib.datai.nanofaas.modules.asyncqueue.PerFunctionSchedulingStrategy",
                "it.unimib.datai.nanofaas.modules.syncqueue.SharedQueueSchedulingStrategy")) {
            try { Class.forName(name); profiles.add(name); }
            catch (ClassNotFoundException absentModule) { /* This artifact excludes that strategy. */ }
        }
        return profiles.stream();
    }

    @ParameterizedTest(name = "hint recovery: {0}")
    @MethodSource("profiles")
    void retryHonorsHintAndPreservesIdentity(String profile) throws Exception {
        try (var f = new Fixture(profile, Duration.ofSeconds(30))) {
            f.server.enqueue(busy());
            f.server.enqueue(ok());
            f.start();
            assertThat(f.server.takeRequest(5, TimeUnit.SECONDS).getHeader("X-Dispatch-Attempt")).isEqualTo("1");
            assertThat(f.publications.poll(5, TimeUnit.SECONDS)).isEqualTo(NOW.plusSeconds(1));
            assertThat(f.capacity.inFlight("fn")).isZero();
            f.advance(NOW.plusMillis(999));
            assertThat(f.server.getRequestCount()).isEqualTo(1);
            f.advance(NOW.plusSeconds(1));
            var second = f.server.takeRequest(5, TimeUnit.SECONDS);
            assertThat(second).isNotNull();
            assertThat(second.getHeader("X-Dispatch-Attempt")).isEqualTo("2");
            assertThat(second.getHeader("X-Execution-Id")).isEqualTo("e1");
            assertThat(f.record.completion().get(5, TimeUnit.SECONDS).success()).isTrue();
            assertThat(f.meters.get("function_retry_total").tag("function", "fn").counter().count()).isEqualTo(1);
        }
    }

    @ParameterizedTest(name = "attempt budget: {0}")
    @MethodSource("profiles")
    void persistentFailureStopsAfterFourAttempts(String profile) throws Exception {
        try (var f = new Fixture(profile, Duration.ofSeconds(30))) {
            for (int i = 0; i < 4; i++) f.server.enqueue(busy());
            f.start();
            for (int attempt = 1; attempt <= 3; attempt++) {
                assertThat(f.publications.poll(5, TimeUnit.SECONDS)).isEqualTo(NOW.plusSeconds(attempt));
                f.advance(NOW.plusSeconds(attempt));
            }
            assertThat(f.record.completion().get(5, TimeUnit.SECONDS).success()).isFalse();
            assertThat(f.server.getRequestCount()).isEqualTo(4);
            assertThat(f.record.task().attempt()).isEqualTo(4);
        }
    }

    @ParameterizedTest(name = "function envelope: {0}")
    @MethodSource("profiles")
    void functionSelected429IsOneSuccessfulEnvelope(String profile) throws Exception {
        try (var f = new Fixture(profile, Duration.ofSeconds(30))) {
            f.server.enqueue(busy().addHeader("X-NanoFaaS-Function-Status", "true").setBody("{\"ok\":true}"));
            f.start();
            assertThat(f.record.completion().get(5, TimeUnit.SECONDS).success()).isTrue();
            assertThat(f.publications).isEmpty();
            assertThat(f.server.getRequestCount()).isEqualTo(1);
        }
    }

    @ParameterizedTest(name = "expiry: {0}")
    @MethodSource("profiles")
    void administrativeExpiryRetiresWaitingRetry(String profile) throws Exception {
        try (var f = new Fixture(profile, Duration.ofSeconds(30))) {
            f.server.enqueue(busy());
            f.start();
            assertThat(f.publications.poll(5, TimeUnit.SECONDS)).isNotNull();
            f.ticker.set(Duration.ofMinutes(2).toNanos());
            ExecutionFixtures.inFlight(f.store);
            assertThat(f.record.completion().get(5, TimeUnit.SECONDS).error().code()).isEqualTo("EXECUTION_EXPIRED");
            f.advance(NOW.plusSeconds(1));
            assertThat(f.server.getRequestCount()).isEqualTo(1);
            assertThat(f.capacity.inFlight("fn")).isZero();
        }
    }

    @ParameterizedTest(name = "waiter replay: {0}")
    @MethodSource("profiles")
    void shortWaiterBudgetDoesNotCancelSharedCompletion(String profile) throws Exception {
        try (var f = new Fixture(profile, Duration.ofSeconds(30))) {
            // Factory-created records use the system clock. Keep the controlled HTTP hint well
            // beyond their local backoff, yet inside the store's one-minute lifetime (a retry due
            // after it concludes at once), then drive the scheduler to the captured due instant.
            f.now.set(Instant.now().plusSeconds(10));
            f.server.enqueue(busy());
            f.server.enqueue(ok());
            var metrics = new Metrics(f.meters, new FunctionCapacityRegistry());
            var keys = ExecutionFixtures.keysOf(f.store);
            var runtime = TestWaiterCapacity.runtime(f.store, keys, metrics, f.capacity, "fn");
            var coordinator = new ReactiveInvocationCoordinator(NoOpInvocationEnqueuer.INSTANCE, metrics,
                    null, null, f.handler, new InvocationResponseMapper(), runtime.waiters());
            var spec = f.task.functionSpec();
            var request = new InvocationRequest("keyed payload", null);
            var initial = runtime.factory().createOrReuseExecution("fn", spec, request,
                    "retry-key", null, InvocationKind.SYNC);
            var record = initial.executionRecord();
            var executionId = record.executionId();
            var longWaiter = coordinator.invoke(initial, spec, 10_000).toFuture();

            Instant due = f.publications.poll(5, TimeUnit.SECONDS);
            assertThat(due).isEqualTo(f.now.get().plusSeconds(1));
            assertThat(record.state()).isEqualTo(ExecutionState.QUEUED);
            assertThat(record.task().attempt()).isEqualTo(2);
            var waitingLookup = runtime.factory().createOrReuseExecution("fn", spec, request,
                    "retry-key", null, InvocationKind.SYNC);
            assertThat(waitingLookup.isNew()).isFalse();
            assertThat(waitingLookup.executionRecord()).isSameAs(record);
            var shortWaiter = coordinator.invoke(waitingLookup, spec, 1).block(Duration.ofSeconds(5));
            assertThat(shortWaiter.response().status()).isEqualTo("timeout");
            assertThat(shortWaiter.response().executionId()).isEqualTo(executionId);
            assertThat(record.state()).isEqualTo(ExecutionState.QUEUED);
            assertThat(record.completion()).isNotDone();
            assertThat(f.server.getRequestCount()).isEqualTo(1);

            f.advance(due);
            var result = longWaiter.get(5, TimeUnit.SECONDS);
            assertThat(result.response().status()).isEqualTo("success");
            assertThat(result.response().output()).isEqualTo("ok");
            // Future completion precedes archival; wait for the real settlement boundary
            // before testing the archived-key replay branch.
            org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
                assertThat(f.store.outcomeOf(executionId)).isNotNull();
                assertThat(f.store.getOrNull(executionId)).isNull();
            });
            var replayLookup = runtime.factory().createOrReuseExecution("fn", spec, request,
                    "retry-key", null, InvocationKind.SYNC);
            assertThat(replayLookup.isNew()).isFalse();
            assertThat(replayLookup).isInstanceOfSatisfying(InvocationExecutionFactory.ExecutionLookup.Settled.class,
                    settled -> assertThat(settled.executionId()).isEqualTo(executionId));
            var replay = coordinator.invoke(replayLookup, spec, 1).block(Duration.ofSeconds(5));
            assertThat(replay.response().executionId()).isEqualTo(executionId);
            assertThat(replay.response().status()).isEqualTo("success");
            assertThat(replay.response().output()).isEqualTo(result.response().output());
            f.advance(due.plusSeconds(5));
            assertThat(f.server.getRequestCount()).isEqualTo(2);
            assertThat(f.publications).isEmpty();
        }
    }

    @ParameterizedTest(name = "connection recovery: {0}")
    @MethodSource("profiles")
    void connectionFailureRecoversAfterLocalBackoff(String profile) throws Exception {
        try (var f = new Fixture(profile, Duration.ofSeconds(30))) {
            f.server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START));
            f.server.enqueue(ok());
            f.start();
            Instant due = f.publications.poll(5, TimeUnit.SECONDS);
            assertThat(due).isBetween(NOW.plusMillis(50), NOW.plusMillis(100));
            f.advance(due.minusNanos(1));
            assertThat(f.record.task().attempt()).isEqualTo(2);
            assertThat(f.record.completion()).isNotDone();
            f.advance(due);
            assertThat(f.record.completion().get(5, TimeUnit.SECONDS).success()).isTrue();
        }
    }

    /**
     * A warm runtime reports a handler failure in its HTTP response alone. The control plane
     * retries it under the same execution ID up to the configured budget and concludes once, as a
     * gateway error: the runtime's own 500 never reaches the caller as such.
     */
    @ParameterizedTest(name = "platform error: {0}")
    @MethodSource("profiles")
    void aPlatformErrorResponseIsRetriedAndConcludesOnce(String profile) throws Exception {
        try (var f = new Fixture(profile, Duration.ofSeconds(30))) {
            for (int i = 0; i < 4; i++) f.server.enqueue(handlerError());
            f.start();
            for (int attempt = 1; attempt <= 3; attempt++) f.advance(f.publications.poll(5, TimeUnit.SECONDS));
            var result = f.record.completion().get(5, TimeUnit.SECONDS);
            assertThat(result.success()).isFalse();
            assertThat(result.statusCode()).isEqualTo(502);
            assertThat(result.error().code()).isEqualTo("EXTERNAL_ERROR");
            assertThat(f.server.getRequestCount()).isEqualTo(4);
            for (int attempt = 1; attempt <= 4; attempt++) {
                var request = f.server.takeRequest(1, TimeUnit.SECONDS);
                assertThat(request.getHeader("X-Execution-Id")).isEqualTo("e1");
                assertThat(request.getHeader("X-Dispatch-Attempt")).isEqualTo(String.valueOf(attempt));
            }
            assertThat(f.publications).isEmpty();
        }
    }

    /** The runtime received the request but its response was lost: the next attempt answers. */
    @ParameterizedTest(name = "lost response: {0}")
    @MethodSource("profiles")
    void aResponseLostAfterTheRequestIsRetriedUnderTheSameIdentity(String profile) throws Exception {
        try (var f = new Fixture(profile, Duration.ofSeconds(30))) {
            f.server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST));
            f.server.enqueue(ok());
            f.start();
            f.advance(f.publications.poll(5, TimeUnit.SECONDS));
            var result = f.record.completion().get(5, TimeUnit.SECONDS);
            assertThat(result.success()).isTrue();
            assertThat(result.output()).isEqualTo("ok");
            assertThat(f.server.takeRequest(1, TimeUnit.SECONDS).getHeader("X-Dispatch-Attempt")).isEqualTo("1");
            var second = f.server.takeRequest(1, TimeUnit.SECONDS);
            assertThat(second.getHeader("X-Dispatch-Attempt")).isEqualTo("2");
            assertThat(second.getHeader("X-Execution-Id")).isEqualTo("e1");
            assertThat(f.server.getRequestCount()).isEqualTo(2);
        }
    }

    /**
     * An upstream hint that outlasts the execution's whole lifetime (one minute here) leaves the
     * retry nothing to do but wait to be expired as EXECUTION_EXPIRED. The execution concludes at
     * once with the function's own answer instead, in every admission profile. The sync queue's
     * wait is set longer than the hint, so only the lifetime decides.
     */
    @ParameterizedTest(name = "beyond lifetime: {0}")
    @MethodSource("profiles")
    void aRetryDueAfterTheExecutionsLifetimeConcludesWithTheFunctionsAnswer(String profile) throws Exception {
        try (var f = new Fixture(profile, Duration.ofMinutes(5))) {
            f.server.enqueue(new MockResponse().setResponseCode(429).addHeader("Retry-After", "120").setBody("busy"));
            f.start();

            var result = f.record.completion().get(5, TimeUnit.SECONDS);

            assertThat(result.success()).isFalse();
            assertThat(result.statusCode()).isEqualTo(429);
            assertThat(result.headers()).containsEntry("Retry-After", "120");
            assertThat(f.publications).isEmpty();
            assertThat(f.server.getRequestCount()).isEqualTo(1);
        }
    }

    static Stream<String> syncProfiles() {
        return profiles().filter(profile -> profile.contains("syncqueue.Shared"));
    }

    /**
     * The upstream hint (1 s) outlasts the sync queue's wait (100 ms): the retry could only have
     * expired in the queue. The caller gets the function's own answer, its Retry-After included,
     * at once, instead of a QUEUE_TIMEOUT once the queue deadline passes.
     */
    @ParameterizedTest(name = "queue deadline: {0}", allowZeroInvocations = true)
    @MethodSource("syncProfiles")
    void aRetryTheQueueDeadlineWouldExpireConcludesWithTheFunctionsAnswer(String profile) throws Exception {
        try (var f = new Fixture(profile, Duration.ofMillis(100))) {
            f.server.enqueue(busy());
            f.start();
            assertThat(f.publications.poll(5, TimeUnit.SECONDS)).isEqualTo(NOW.plusSeconds(1));

            var result = f.record.completion().get(5, TimeUnit.SECONDS);

            assertThat(result.success()).isFalse();
            assertThat(result.statusCode()).isEqualTo(429);
            assertThat(result.error().code()).isNotEqualTo("QUEUE_TIMEOUT");
            assertThat(result.headers()).containsEntry("Retry-After", "1");
            f.advance(NOW.plusSeconds(1));
            assertThat(f.server.getRequestCount()).isEqualTo(1);
        }
    }

    private static MockResponse busy() {
        return new MockResponse().setResponseCode(429).addHeader("Retry-After", "1").setBody("busy");
    }

    private static MockResponse handlerError() {
        return new MockResponse().setResponseCode(500).addHeader("Content-Type", "application/json")
                .setBody("{\"error\":{\"code\":\"HANDLER_ERROR\",\"message\":\"Handler failed\"}}");
    }

    private static MockResponse ok() {
        return new MockResponse().addHeader("Content-Type", "application/json").setBody("\"ok\"");
    }

    private static final class Fixture implements AutoCloseable {
        final MockWebServer server = new MockWebServer();
        final AtomicReference<Instant> now = new AtomicReference<>(NOW);
        final AtomicLong ticker = new AtomicLong();
        final Clock clock = mock(Clock.class);
        final FunctionCapacityRegistry capacity = new FunctionCapacityRegistry();
        final ExecutionStore store = ExecutionFixtures.store(ExecutionFixtures.properties(Duration.ofMinutes(5),
                Duration.ofMinutes(1), Duration.ofSeconds(30), 100), ticker::get);
        final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        final BlockingQueue<Instant> publications = new LinkedBlockingQueue<>();
        final Queue<Runnable> timers = new ConcurrentLinkedQueue<>();
        final Queue<Runnable> workers = new ConcurrentLinkedQueue<>();
        final SchedulerEngine engine;
        final ExecutorBackedInvocationEnqueuer direct;
        final ExecutionCompletionHandler handler;
        final InvocationTask task;
        final ExecutionRecord record;

        @SuppressWarnings("unchecked")
        Fixture(String profile, Duration queueWait) throws Exception {
            server.start();
            when(clock.instant()).thenAnswer(call -> now.get());
            capacity.register("fn", 1);
            var handlerRef = new AtomicReference<ExecutionCompletionHandler>();
            RetryScheduler retry;
            if (profile.equals("direct")) {
                engine = null;
                var timer = mock(ScheduledExecutorService.class);
                var worker = mock(ExecutorService.class);
                doAnswer(call -> { timers.add(call.getArgument(0)); return mock(ScheduledFuture.class); })
                        .when(timer).schedule(any(Runnable.class), anyLong(), eq(TimeUnit.NANOSECONDS));
                doAnswer(call -> { workers.add(call.getArgument(0)); return null; }).when(worker).execute(any());
                direct = new ExecutorBackedInvocationEnqueuer(t -> handlerRef.get().dispatch(t),
                        capacity, worker, timer, 264, clock, store);
                retry = direct;
            } else {
                direct = null;
                var strategy = (SchedulingStrategy) Class.forName(profile).getConstructor().newInstance();
                var pending = new PendingWorkStore(100);
                var dispatch = mock(EngineDispatch.class);
                when(dispatch.tryAcquire(any())).thenAnswer(call -> capacity.tryAcquireLease("fn", 1));
                doAnswer(call -> { handlerRef.get().dispatch(call.getArgument(0)); return null; })
                        .when(dispatch).submit(any());
                doAnswer(call -> { recordTimeout(store, call.getArgument(0)); return null; })
                        .when(dispatch).expired(any());
                engine = new SchedulerEngine(pending, new StrategyRegistry(List.of(strategy)), strategy.id(),
                        dispatch, generation -> true, generation -> generation.equals(capacity.activeGeneration("fn")),
                        clock, ticker::get);
                store.onTerminal(r -> engine.removeExecution(r.executionId()));
                ObjectProvider<SchedulerEngine> provider = mock(ObjectProvider.class);
                when(provider.getObject()).thenReturn(engine);
                ObjectProvider<EngineSyncQueueGateway> syncProvider = mock(ObjectProvider.class);
                var admission = profile.contains("syncqueue.Shared")
                        ? EngineInvocationEnqueuer.AdmissionProfile.SYNC_QUEUE
                        : EngineInvocationEnqueuer.AdmissionProfile.FUNCTION_QUEUE;
                var sequence = new AtomicLong();
                if (admission == EngineInvocationEnqueuer.AdmissionProfile.SYNC_QUEUE) {
                    var config = mock(SyncQueueConfigSource.class);
                    when(config.syncQueueMaxQueueWait()).thenReturn(queueWait);
                    var controller = mock(SyncQueueAdmissionController.class);
                    when(controller.evaluate(any(), anyInt(), any())).thenReturn(SyncQueueAdmissionResult.accepted(0));
                    var gateway = new EngineSyncQueueGateway(config, controller, mock(WaitEstimator.class),
                            provider, pending, capacity, sequence::incrementAndGet, admission, name -> {}, (name, reason) -> {}, clock);
                    when(syncProvider.getIfAvailable()).thenReturn(gateway);
                }
                retry = new EngineInvocationEnqueuer(provider, capacity, sequence::incrementAndGet,
                        admission, true, syncProvider, clock, store);
            }
            // Package-private clock injection is intentionally confined to this integration fixture.
            var constructor = ExternalDispatcher.class.getDeclaredConstructor(WebClient.class, Clock.class);
            constructor.setAccessible(true);
            var external = constructor.newInstance(WebClient.create(), clock);
            var metrics = new Metrics(meters, new FunctionCapacityRegistry());
            metrics.registerFunction("fn");
            handler = ServiceFixtures.completionHandler(store, (next, due, rejected) -> {
                boolean accepted = retry.enqueue(next, due, rejected);
                publications.add(due); // Barrier: adapter insertion has completed.
                return accepted;
            }, DispatchFixtures.router(mock(LocalDispatcher.class), external), metrics,
                    null, capacity, new RetryProperties(Duration.ofMillis(100), Duration.ofSeconds(2)));
            handlerRef.set(handler);
            var spec = new FunctionSpec("fn", "image", null, null, null, 30000, 1, 10, 3,
                    server.url("/invoke").toString(), ExecutionMode.EXTERNAL, null, null, null);
            task = new InvocationTask("e1", "fn", spec, new InvocationRequest("in", null),
                    null, null, NOW, 1, InvocationKind.SYNC);
            record = ExecutionFixtures.record("e1", task, new TimeSource(now::get, ticker::get), capacity);
            store.put(record);
        }

        void start() { handler.dispatchDirect(task); }

        void advance(Instant time) {
            now.set(time);
            if (engine != null) engine.tick();
            else {
                int count = timers.size();
                for (int i = 0; i < count; i++) timers.remove().run();
                Runnable worker;
                while ((worker = workers.poll()) != null) worker.run();
            }
        }

        private static void recordTimeout(ExecutionStore store, InvocationTask task) {
            var record = store.getOrNull(task.executionId());
            if (record != null) { ExecutionFixtures.timeOut(record); store.settle(record); }
        }

        @Override public void close() throws Exception {
            if (engine != null) engine.close();
            if (direct != null) direct.shutdown();
            server.shutdown();
            meters.close();
        }
    }
}
