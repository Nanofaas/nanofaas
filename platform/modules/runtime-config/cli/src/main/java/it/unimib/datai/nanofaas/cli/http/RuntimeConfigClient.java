package it.unimib.datai.nanofaas.cli.http;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Map;

public final class RuntimeConfigClient {
    private static final String PATH = "v1/admin/runtime-config";
    private final ControlPlaneClient client;

    public RuntimeConfigClient(ControlPlaneClient client) {
        this.client = client;
    }

    public RuntimeConfigSnapshot getRuntimeConfig() {
        return client.exchange("GET", PATH, null, Map.of(), 200, RuntimeConfigSnapshot.class);
    }

    public JsonNode getRuntimeConfig(String namespace) {
        return client.getJson(path(namespace));
    }

    public JsonNode validateRuntimeConfig(String namespace, Map<String, Object> values) {
        return client.exchange("POST", path(namespace) + "/validate", values, Map.of(), 200, JsonNode.class);
    }

    public RuntimeConfigPatchResponse patchRuntimeConfig(String namespace, RuntimeConfigPatchRequest request) {
        return client.exchange("PATCH", path(namespace), request, Map.of(), 200, RuntimeConfigPatchResponse.class);
    }

    private static String path(String namespace) {
        return PATH + "/" + ControlPlaneClient.encodePathSegment(namespace);
    }
}
