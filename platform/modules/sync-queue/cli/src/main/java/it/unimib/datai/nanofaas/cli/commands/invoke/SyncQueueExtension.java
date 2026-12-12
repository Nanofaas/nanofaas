package it.unimib.datai.nanofaas.cli.commands.invoke;

import it.unimib.datai.nanofaas.cli.http.ControlPlaneHttpException;
import picocli.CommandLine;

public final class SyncQueueExtension {
    private SyncQueueExtension() {}

    public static void register(CommandLine root) {
        InvokeCommand invoke = root.getSubcommands().get("invoke").getCommand();
        invoke.onFailure(SyncQueueExtension::explainRejection);
    }

    private static RuntimeException explainRejection(ControlPlaneHttpException failure) {
        if (failure.getStatus() != 429) return failure;
        var reason = failure.header("X-Queue-Reject-Reason");
        if (reason.isEmpty()) return failure;
        String retry = failure.header("Retry-After").map(value -> ", Retry-After: " + value).orElse("");
        return new IllegalStateException(failure.getMessage() + " (queue: " + reason.get() + retry + ")", failure);
    }
}
