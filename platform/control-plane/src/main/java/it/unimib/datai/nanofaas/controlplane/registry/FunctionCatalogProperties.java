package it.unimib.datai.nanofaas.controlplane.registry;

import java.nio.file.Path;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Where the function catalog is persisted, and how a failed restore is retried.
 *
 * @param path the catalog file
 * @param restoreRetryInterval how often a function whose startup reconcile failed is retried
 */
@ConfigurationProperties(prefix = "nanofaas.registry")
public record FunctionCatalogProperties(@DefaultValue("build/nanofaas/functions.json") Path path,
                                        @DefaultValue("30s") Duration restoreRetryInterval) {
    public FunctionCatalogProperties {
        if (restoreRetryInterval == null || restoreRetryInterval.isNegative() || restoreRetryInterval.isZero()) {
            throw new IllegalArgumentException("nanofaas.registry.restore-retry-interval must be positive");
        }
    }
}
