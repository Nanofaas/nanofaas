package it.unimib.datai.nanofaas.controlplane.dispatch;

import it.unimib.datai.nanofaas.common.model.InvocationResult;
import it.unimib.datai.nanofaas.executionruntimeapi.InvocationTask;
import org.springframework.context.annotation.Primary;
import org.springframework.web.reactive.function.client.WebClient;

import java.util.concurrent.CompletableFuture;

/** Test transport for EXTERNAL fixtures without an HTTP endpoint. Never packaged with the server. */
@Primary
public class EchoDispatcher extends ExternalDispatcher {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(EchoDispatcher.class);

    public EchoDispatcher() {
        super(WebClient.create());
    }

    /** A task whose raw completion, not a cancellation request, releases the slot. */
    public static CompletableFuture<DispatchResult> nonInterruptibleWork() {
        return new CompletableFuture<>() {
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                return false;
            }
        };
    }

    @Override
    public CompletableFuture<DispatchResult> dispatch(InvocationTask task) {
        if (task.functionSpec() != null && task.functionSpec().endpointUrl() != null) {
            return super.dispatch(task);
        }
        InvocationLogs.event(LOG, task, "dispatch-echo");
        return CompletableFuture.completedFuture(
                DispatchResult.warm(InvocationResult.success(task.request().input())));
    }
}
