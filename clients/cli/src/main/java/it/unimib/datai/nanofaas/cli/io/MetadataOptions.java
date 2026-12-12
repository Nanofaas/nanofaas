package it.unimib.datai.nanofaas.cli.io;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Parses repeatable CLI metadata options into the request metadata map. */
public final class MetadataOptions {
    private MetadataOptions() {}

    /** Returns null when no options were supplied, preserving the existing request shape. */
    public static Map<String, String> parse(List<String> entries) {
        if (entries == null || entries.isEmpty()) {
            return null;
        }

        Map<String, String> metadata = new LinkedHashMap<>();
        for (String entry : entries) {
            int separator = entry == null ? -1 : entry.indexOf('=');
            if (separator <= 0 || entry.substring(0, separator).isBlank()) {
                throw new IllegalArgumentException("Metadata must use KEY=VALUE with a non-empty key: " + entry);
            }
            String key = entry.substring(0, separator);
            String value = entry.substring(separator + 1);
            if (metadata.containsKey(key)) {
                throw new IllegalArgumentException("Metadata key is repeated: " + key);
            }
            metadata.put(key, value);
        }
        return metadata;
    }
}
