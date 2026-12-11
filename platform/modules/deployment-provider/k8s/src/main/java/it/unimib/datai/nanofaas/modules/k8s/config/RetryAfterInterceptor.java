package it.unimib.datai.nanofaas.modules.k8s.config;

import io.fabric8.kubernetes.client.http.HttpRequest;
import io.fabric8.kubernetes.client.http.HttpResponse;
import io.fabric8.kubernetes.client.http.Interceptor;

import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Makes a throttled management request wait for the API server's {@code Retry-After} (#299).
 * Fabric8 8.0.0 computes the larger of its backoff and that header for a 429 or 5xx, then
 * schedules the retry after the plain backoff ({@code AsyncUtils.retryWithExponentialBackoff}
 * passes {@code retryInterval}, not the value it computed). Fabric8 waits for this callback before
 * deciding the retry, so holding the failure that long puts the retry no sooner than the server
 * asked. ponytail: capped at 5 s (or the request timeout, if shorter), the slack Fabric8 adds to
 * an attempt's timeout, past which the attempt would time out instead; the API server's
 * priority-and-fairness 429 asks for 1 s. Drop this once Fabric8 schedules the value it computes.
 */
final class RetryAfterInterceptor implements Interceptor {
    static final String NAME = "nanofaas-retry-after";
    private static final long MAX_DELAY_MS = 5_000;

    private final long maxDelayMs;

    RetryAfterInterceptor(Integer requestTimeoutMs) {
        this.maxDelayMs = requestTimeoutMs != null && requestTimeoutMs > 0
                ? Math.min(requestTimeoutMs, MAX_DELAY_MS)
                : MAX_DELAY_MS;
    }

    @Override
    public CompletableFuture<Boolean> afterFailure(HttpRequest.Builder builder, HttpResponse<?> response,
                                                   RequestTags tags) {
        long delayMs = response.code() == 429 || response.code() >= 500
                ? Math.min(retryAfterMillis(response.header("Retry-After")), maxDelayMs)
                : 0;
        if (delayMs <= 0) {
            return CompletableFuture.completedFuture(false);
        }
        return CompletableFuture.supplyAsync(() -> false,
                CompletableFuture.delayedExecutor(delayMs, TimeUnit.MILLISECONDS));
    }

    /** Delay-seconds or an HTTP-date, as Fabric8 reads it; anything else asks for no delay. */
    static long retryAfterMillis(String retryAfter) {
        if (retryAfter == null) {
            return 0;
        }
        try {
            return Long.parseLong(retryAfter.trim()) * 1000L;
        } catch (NumberFormatException _) {
            // Not delay-seconds: try the HTTP-date form.
        }
        try {
            return ZonedDateTime.parse(retryAfter.trim(), DateTimeFormatter.RFC_1123_DATE_TIME)
                    .toInstant().toEpochMilli() - System.currentTimeMillis();
        } catch (DateTimeParseException _) {
            return 0;
        }
    }
}
