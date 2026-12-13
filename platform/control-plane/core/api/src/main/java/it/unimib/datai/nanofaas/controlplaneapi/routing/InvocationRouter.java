package it.unimib.datai.nanofaas.controlplaneapi.routing;

import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.common.model.InvocationResult;
import it.unimib.datai.nanofaas.executionruntimeapi.InvocationTask;
import it.unimib.datai.nanofaas.executionruntimeapi.PlannedInvocationRoute;
import org.reactivestreams.Publisher;

/**
 * A single-hop routing decision. The host retains admission and completion ownership.
 * Remote calls emit exactly one result and complete, or signal an error. The transport
 * must finish reading the request body before signalling completion or error.
 */
public interface InvocationRouter {
    String OFFLOAD_FAILED_CODE = "OFFLOAD_FAILED";
    String OFFLOAD_TIMEOUT_CODE = "OFFLOAD_TIMEOUT";

    default PlannedInvocationRoute planRoute(InvocationTask task, OffloadContext context) {
        if (context.invalidMetadata()) {
            return PlannedInvocationRoute.reject("invalid native offload metadata");
        }
        if (context.metadata() != null) {
            return "cloud".equals(context.metadata().assignment())
                    ? PlannedInvocationRoute.local("cloud")
                    : PlannedInvocationRoute.reject("native assignment gateway unavailable");
        }
        return PlannedInvocationRoute.legacy();
    }

    default Publisher<PlannedRemoteResult> invokePlannedRemote(InvocationTask task, PlannedInvocationRoute route,
                                                               OffloadContext context, int timeoutBudgetMs) {
        throw new RemoteInvocationException(route.targetUrl(), false, "planned routing unavailable");
    }

    default boolean hasPlannedRouting(FunctionSpec spec) { return false; }
    boolean enabled();
    boolean shouldOffloadEagerly(FunctionSpec spec);
    boolean shouldOffloadOnPressure(FunctionSpec spec);
    String targetUrl(FunctionSpec spec);
    Publisher<InvocationResult> invokeRemote(InvocationTask task, OffloadTrigger trigger,
                                            OffloadContext context, int timeoutBudgetMs);
}
