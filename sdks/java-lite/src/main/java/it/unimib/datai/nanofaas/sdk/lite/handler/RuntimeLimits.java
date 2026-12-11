package it.unimib.datai.nanofaas.sdk.lite.handler;

import java.util.concurrent.atomic.AtomicBoolean;

final class RuntimeLimits {
    static final int DEFAULT_HANDLERS = 32;
    static final int DEFAULT_INPUT_BYTES = 1024 * 1024;
    static final int DEFAULT_OUTPUT_BYTES = 1024 * 1024;
    static final int DEFAULT_BODY_READ_TIMEOUT_MS = 10_000;
    static final int DEFAULT_SHUTDOWN_TIMEOUT_MS = 5_000;

    final int maxInputBytes;
    final int maxOutputBytes;
    final int bodyReadTimeoutMs;
    final int shutdownTimeoutMs;
    private final int maxHandlers;
    private int activeHandlers;
    private boolean accepting = true;

    RuntimeLimits(int maxHandlers, int maxInputBytes, int maxOutputBytes) {
        this(maxHandlers, maxInputBytes, maxOutputBytes, DEFAULT_BODY_READ_TIMEOUT_MS, DEFAULT_SHUTDOWN_TIMEOUT_MS);
    }

    RuntimeLimits(int maxHandlers, int maxInputBytes, int maxOutputBytes, int bodyReadTimeoutMs,
                  int shutdownTimeoutMs) {
        if (maxHandlers <= 0 || maxInputBytes <= 0 || maxOutputBytes <= 0 || bodyReadTimeoutMs <= 0
                || shutdownTimeoutMs <= 0) {
            throw new IllegalArgumentException("runtime limits must be finite and positive");
        }
        this.maxHandlers = maxHandlers;
        this.maxInputBytes = maxInputBytes;
        this.maxOutputBytes = maxOutputBytes;
        this.bodyReadTimeoutMs = bodyReadTimeoutMs;
        this.shutdownTimeoutMs = shutdownTimeoutMs;
    }

    static RuntimeLimits fromSettings() {
        return new RuntimeLimits(
                setting("nanofaas.handler.max.concurrent", "NANOFAAS_MAX_CONCURRENT_HANDLERS", DEFAULT_HANDLERS),
                setting("nanofaas.input.max.bytes", "NANOFAAS_MAX_INPUT_BYTES", DEFAULT_INPUT_BYTES),
                setting("nanofaas.output.max.bytes", "NANOFAAS_MAX_OUTPUT_BYTES", DEFAULT_OUTPUT_BYTES),
                setting("nanofaas.body.read.timeout.ms", durationEnv("NANOFAAS_BODY_READ_TIMEOUT"), DEFAULT_BODY_READ_TIMEOUT_MS),
                setting("nanofaas.shutdown.timeout.ms", durationEnv("NANOFAAS_SHUTDOWN_TIMEOUT"), DEFAULT_SHUTDOWN_TIMEOUT_MS));
    }

    private static String durationEnv(String portableName) {
        String legacyName = portableName + "_MS";
        return System.getenv(legacyName) == null ? portableName : legacyName;
    }

    synchronized Reservation tryReserveHandler() {
        if (!accepting || activeHandlers >= maxHandlers) return null;
        activeHandlers++;
        return new Reservation(this::releaseHandler);
    }

    synchronized void stopAdmission() { accepting = false; }
    synchronized boolean handlerCapacityExhausted() { return activeHandlers >= maxHandlers; }
    synchronized int activeHandlers() { return activeHandlers; }
    private synchronized void releaseHandler() { activeHandlers--; }

    private static int setting(String property, String environment, int fallback) {
        String raw = System.getProperty(property, System.getenv(environment));
        if (raw == null || raw.isBlank()) return fallback;
        try {
            long value = Long.parseLong(raw);
            if (value <= 0) throw new IllegalArgumentException(property + " must be positive");
            if (value > Integer.MAX_VALUE) throw new IllegalArgumentException(property + " is too large");
            return (int) value;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(property + " must be a finite positive integer", ex);
        }
    }

    static final class Reservation implements AutoCloseable {
        private final Runnable release;
        private final AtomicBoolean closed = new AtomicBoolean();
        private Reservation(Runnable release) { this.release = release; }
        @Override public void close() { if (closed.compareAndSet(false, true)) release.run(); }
    }
}
