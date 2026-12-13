package it.unimib.datai.nanofaas.executionruntimeapi;

import java.time.Instant;

/** Schedules the next attempt of an admitted execution. */
@FunctionalInterface
public interface RetryScheduler {
    /**
     * Publishes the task for dispatch at or after {@code notBefore}.
     * The caller owns cleanup if scheduling returns false or throws.
     * A scheduler returning true signals a later publication refusal by invoking
     * {@code onRejected} once. The callback may run before the method returns true.
     */
    boolean enqueue(InvocationTask task, Instant notBefore, Runnable onRejected);
}
