package it.unimib.datai.nanofaas.controlplane.dispatch;

import it.unimib.datai.nanofaas.common.model.ErrorInfo;
import it.unimib.datai.nanofaas.common.model.ExecutionMode;
import it.unimib.datai.nanofaas.common.model.InvocationResult;
import it.unimib.datai.nanofaas.deploymentproviderapi.ManagedTargetResolution;
import it.unimib.datai.nanofaas.controlplane.registry.ManagedDeploymentCoordinator;
import it.unimib.datai.nanofaas.executionruntimeapi.InvocationTask;
import org.springframework.stereotype.Component;

import java.util.concurrent.CompletableFuture;

@Component
public class DispatcherRouter {
    private final ExternalDispatcher poolDispatcher;
    private final ManagedDeploymentCoordinator deployments;

    public DispatcherRouter(ExternalDispatcher poolDispatcher,
                            ManagedDeploymentCoordinator deployments) {
        this.poolDispatcher = poolDispatcher;
        this.deployments = deployments;
    }

    public CompletableFuture<DispatchResult> dispatchExternal(InvocationTask task) {
        if (task.functionSpec().executionMode() != ExecutionMode.DEPLOYMENT) {
            return poolDispatcher.dispatch(task);
        }
        ManagedTargetResolution resolution = deployments.acquireInvocationTarget(task);
        if (!resolution.supported()) {
            return poolDispatcher.dispatch(task);
        }
        if (resolution.target() == null) {
            return CompletableFuture.completedFuture(DispatchResult.warm(new InvocationResult(false, null,
                    new ErrorInfo("RUNTIME_HANDLER_SATURATED", "No admissible managed replica"), 503, null, null)));
        }
        return poolDispatcher.dispatch(task, resolution.target());
    }
}
