package it.unimib.datai.nanofaas.controlplane.execution;

import it.unimib.datai.nanofaas.controlplane.capacity.QueuedInputLease;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/** A queued-input lease that runs its release action exactly once, whoever closes it first. */
final class ReleaseOnceQueuedInputLease implements QueuedInputLease {
    private final Runnable release;
    private final AtomicBoolean closed = new AtomicBoolean();

    ReleaseOnceQueuedInputLease(Runnable release) {
        this.release = Objects.requireNonNull(release, "release");
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) release.run();
    }
}
