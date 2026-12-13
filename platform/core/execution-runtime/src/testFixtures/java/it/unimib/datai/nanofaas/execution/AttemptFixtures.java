package it.unimib.datai.nanofaas.execution;

import it.unimib.datai.nanofaas.controlplane.capacity.FunctionCapacityRegistry;
import it.unimib.datai.nanofaas.controlplane.execution.ExecutionStore;
import it.unimib.datai.nanofaas.controlplaneapi.service.RetryScheduler;

import io.netty.util.HashedWheelTimer;
import io.netty.util.Timer;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/** Builds an {@link AttemptCoordinator} with the platform's default retry backoff (100 ms to 2 s). */
public final class AttemptFixtures {
    /** One timer wheel for every test's attempt deadlines, as the application has one; its thread is a daemon. */
    public static final Timer DEADLINES =
            new HashedWheelTimer(Thread.ofPlatform().name("attempt-deadlines").daemon().factory(), 10, TimeUnit.MILLISECONDS);

    private AttemptFixtures() {
    }

    public static AttemptCoordinator coordinator(ExecutionStore executionStore, FunctionCapacityRegistry capacity,
                                                 RetryScheduler retry, AttemptTransport transport,
                                                 AttemptObserver observer) {
        return new AttemptCoordinator(executionStore, capacity, retry, transport, observer,
                new RetryBackoff(Duration.ofMillis(100), Duration.ofSeconds(2),
                        () -> ThreadLocalRandom.current().nextDouble()), DEADLINES);
    }
}
