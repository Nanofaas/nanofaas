package it.unimib.datai.nanofaas.cli.http;

import it.unimib.datai.nanofaas.common.model.InvocationRequest;
import it.unimib.datai.nanofaas.common.model.InvocationResponse;

import java.util.HashMap;

public final class AsyncQueueClient {
    private final ControlPlaneClient client;

    public AsyncQueueClient(ControlPlaneClient client) {
        this.client = client;
    }

    public InvocationResponse enqueue(String name, InvocationRequest request, String idempotencyKey, String traceId) {
        var headers = new HashMap<String, String>();
        if (idempotencyKey != null && !idempotencyKey.isBlank()) headers.put("Idempotency-Key", idempotencyKey);
        if (traceId != null && !traceId.isBlank()) headers.put("X-Trace-Id", traceId);
        String path = "v1/functions/" + ControlPlaneClient.encodePathSegment(name) + ":enqueue";
        return client.exchange("POST", path, request, headers, 202, InvocationResponse.class);
    }
}
