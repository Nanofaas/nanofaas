package it.unimib.datai.nanofaas.syncqueueapi;

import java.time.Duration;

/**
 * Holds the runtime-tunable sync-queue defaults.
 * A composed host binds these values from {@code SyncQueueProperties}.
 */
public record SyncQueueRuntimeDefaults(
        boolean enabled,
        boolean admissionEnabled,
        Duration maxEstimatedWait,
        Duration maxQueueWait,
        int retryAfterSeconds
) {

    /**
     * Returns conservative defaults for a standalone configuration source.
     */
    public static SyncQueueRuntimeDefaults defaults() {
        return new SyncQueueRuntimeDefaults(
                false,
                false,
                Duration.ofSeconds(2),
                Duration.ofSeconds(2),
                2
        );
    }
}
