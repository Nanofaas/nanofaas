package it.unimib.datai.nanofaas.controlplaneapi.scheduler;

import it.unimib.datai.nanofaas.executionruntimeapi.InvocationTask;

/**
 * Dispatches an admitted attempt with its acquired ownership. The core owns the
 * transport, retry policy and terminal result; schedulers only select work.
 */
@FunctionalInterface
public interface InvocationDispatch {
    void dispatch(InvocationTask task);
}
