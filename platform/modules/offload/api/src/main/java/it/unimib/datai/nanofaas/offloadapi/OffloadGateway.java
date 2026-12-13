package it.unimib.datai.nanofaas.offloadapi;

import it.unimib.datai.nanofaas.common.model.InvocationResult;
import it.unimib.datai.nanofaas.controlplaneapi.routing.InvocationRouter;
import it.unimib.datai.nanofaas.controlplaneapi.routing.OffloadContext;
import it.unimib.datai.nanofaas.controlplaneapi.routing.OffloadTrigger;
import it.unimib.datai.nanofaas.controlplaneapi.routing.PlannedRemoteResult;
import it.unimib.datai.nanofaas.executionruntimeapi.InvocationTask;
import it.unimib.datai.nanofaas.executionruntimeapi.PlannedInvocationRoute;
import reactor.core.publisher.Mono;

/** Reactive forwarding API supplied by the offload module. */
public interface OffloadGateway extends InvocationRouter {
    @Override
    Mono<InvocationResult> invokeRemote(InvocationTask task, OffloadTrigger trigger,
                                        OffloadContext context, int timeoutBudgetMs);

    @Override
    default Mono<PlannedRemoteResult> invokePlannedRemote(InvocationTask task, PlannedInvocationRoute route,
                                                          OffloadContext context, int timeoutBudgetMs) {
        return Mono.error(new OffloadFailedException(route.targetUrl(), false, "planned routing unavailable"));
    }
}
