package it.unimib.datai.nanofaas.controlplane.capacity;

/**
 * The canonical-input reference carried by a task while a queue physically retains it.
 *
 * <p>The task that carries it is a contract, so its component types cannot name the runtime's
 * retained-input reference. The execution runtime implements this lease over that reference and
 * guarantees that closing it releases the input exactly once, however often and from however many
 * threads it is closed.</p>
 */
public interface QueuedInputLease extends AutoCloseable {
    @Override
    void close();
}
