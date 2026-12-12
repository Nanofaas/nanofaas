package it.unimib.datai.nanofaas.cli.http;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Map;

public final class RuntimeConfigClient {
    private static final String PATH = "v1/admin/runtime-config";
    private RuntimeConfigClient() {}

    public static RuntimeConfigSnapshot getRuntimeConfig(ControlPlaneClient client) {
        return client.exchange("GET", PATH, null, Map.of(), 200, RuntimeConfigSnapshot.class);
    }

    public static JsonNode getRuntimeConfig(ControlPlaneClient client, String namespace) {
        return client.getJson(path(namespace));
    }

    public static JsonNode validateRuntimeConfig(ControlPlaneClient client, String namespace, Map<String, Object> values) {
        return client.exchange("POST", path(namespace) + "/validate", values, Map.of(), 200, JsonNode.class);
    }

    public static RuntimeConfigPatchResponse patchRuntimeConfig(ControlPlaneClient client, String namespace, RuntimeConfigPatchRequest request) {
        return client.exchange("PATCH", path(namespace), request, Map.of(), 200, RuntimeConfigPatchResponse.class);
    }

    private static String path(String namespace) {
        return PATH + "/" + ControlPlaneClient.encodePathSegment(namespace);
    }
}
