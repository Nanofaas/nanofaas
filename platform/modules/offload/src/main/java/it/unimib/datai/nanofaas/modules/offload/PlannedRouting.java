package it.unimib.datai.nanofaas.modules.offload;

import it.unimib.datai.nanofaas.executionruntimeapi.InvocationTask;
import it.unimib.datai.nanofaas.controlplaneapi.routing.OffloadContext;
import it.unimib.datai.nanofaas.executionruntimeapi.PlannedInvocationRoute;

/** Optional placement decisions provided by the one-shot coordinator. */
public interface PlannedRouting {
    boolean manages(String functionName);
    PlannedInvocationRoute route(InvocationTask task, OffloadContext context);
}
