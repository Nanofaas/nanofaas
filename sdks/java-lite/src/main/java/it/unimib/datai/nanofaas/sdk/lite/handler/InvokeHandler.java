package it.unimib.datai.nanofaas.sdk.lite.handler;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import it.unimib.datai.nanofaas.common.model.InvocationRequest;
import it.unimib.datai.nanofaas.common.runtime.FunctionHandler;
import it.unimib.datai.nanofaas.common.runtime.HandlerResponse;
import it.unimib.datai.nanofaas.common.runtime.ResponseHeaderPolicy;
import it.unimib.datai.nanofaas.sdk.lite.FunctionContext;
import it.unimib.datai.nanofaas.sdk.lite.metrics.RuntimeMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.FilterInputStream;
import java.io.InputStream;
import java.time.Duration;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Runs one invocation per request and answers over HTTP only; warm invocations never post a callback. */
@SuppressWarnings("EmptyCatch") // Closing a timed-out request body is best-effort.
public final class InvokeHandler implements HttpHandler {
    private static final Logger log = LoggerFactory.getLogger(InvokeHandler.class);
    private static final String ERROR_KEY = "error";
    private static final String OUTPUT_TOO_LARGE_CODE = "RUNTIME_OUTPUT_TOO_LARGE";
    private static final String OUTPUT_TOO_LARGE_MESSAGE = "Runtime output exceeds configured byte limit";
    private static final String OUTPUT_SERIALIZATION_ERROR_CODE = "OUTPUT_SERIALIZATION_ERROR";
    private static final String MESSAGE_KEY = "message";
    private static final String RETRY_AFTER = "Retry-After";
    private final FunctionHandler functionHandler;
    private final RuntimeMetrics metrics;
    private final ObjectMapper objectMapper;
    private final ObjectReader invocationReader;
    private final String functionName;
    private final String envExecutionId;
    private final long handlerTimeoutMs;
    private final RuntimeLimits limits;
    private final BoundedJson boundedJson;
    private final Object handlerLifecycle = new Object();
    private final Set<HandlerWork> activeHandlers = new HashSet<>();
    private boolean accepting = true;
    private final long containerStartNanos = System.nanoTime();
    private final AtomicBoolean firstInvocation = new AtomicBoolean(true);

    public InvokeHandler(FunctionHandler functionHandler, RuntimeMetrics metrics, ObjectMapper objectMapper,
                         String functionName) {
        this(functionHandler, metrics, objectMapper, functionName,
                setting("nanofaas.handler.timeout.ms", "NANOFAAS_HANDLER_TIMEOUT", 30_000), RuntimeLimits.fromSettings());
    }

    InvokeHandler(FunctionHandler functionHandler, RuntimeMetrics metrics, ObjectMapper objectMapper,
                  String functionName, long handlerTimeoutMs) {
        this(functionHandler, metrics, objectMapper, functionName, handlerTimeoutMs, RuntimeLimits.fromSettings());
    }

    InvokeHandler(FunctionHandler functionHandler, RuntimeMetrics metrics, ObjectMapper objectMapper,
                  String functionName, long handlerTimeoutMs, RuntimeLimits limits) {
        this.functionHandler = functionHandler;
        this.metrics = metrics;
        this.objectMapper = objectMapper;
        this.invocationReader = objectMapper.readerFor(InvocationRequest.class)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.functionName = functionName;
        this.envExecutionId = System.getenv("EXECUTION_ID");
        this.handlerTimeoutMs = handlerTimeoutMs;
        this.limits = limits;
        this.boundedJson = new BoundedJson(objectMapper);
    }

    private static int setting(String property, String environment, int fallback) {
        String value = System.getProperty(property, System.getenv(environment));
        if (value == null || value.isBlank()) return fallback;
        try {
            int parsed = Integer.parseInt(value);
            return parsed > 0 ? parsed : fallback;
        } catch (NumberFormatException _) {
            return fallback;
        }
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        String effectiveExecutionId = executionIdOf(exchange);
        String headerTraceId = exchange.getRequestHeaders().getFirst("X-Trace-Id");
        String traceId = headerTraceId == null || headerTraceId.isBlank()
                ? System.getenv("TRACE_ID") : headerTraceId;
        String dispatchAttempt = exchange.getRequestHeaders().getFirst("X-Dispatch-Attempt");
        if (!admit(exchange)) return;

        boolean isColdStart = firstInvocation.compareAndSet(true, false);
        long initDurationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - containerStartNanos);
        if (isColdStart) {
            metrics.recordColdStart(functionName);
        }

        metrics.incInFlight(functionName);
        long startNanos = System.nanoTime();

        var previousLogContext = org.slf4j.MDC.getCopyOfContextMap();
        org.slf4j.MDC.clear();
        FunctionContext.set(effectiveExecutionId, traceId);
        org.slf4j.MDC.put("functionName", functionName);
        if (dispatchAttempt != null) org.slf4j.MDC.put("attempt", dispatchAttempt);
        try {
            InvocationRequest request = readRequest(exchange);
            if (request == null) return;
            // A malformed body is answered before this check, with or without an execution ID.
            if (effectiveExecutionId == null || effectiveExecutionId.isBlank()) {
                log.error("No execution ID provided (header or ENV)");
                sendJson(exchange, 400, Map.of(ERROR_KEY, "Execution ID not configured"));
                return;
            }
            Object output = invokeWithTimeout(request);

            // Same envelope semantics as the Java SDK's InvokeController: a HandlerResponse is the
            // function deciding its own status, headers and encoding, not a value to serialize.
            HandlerResponse envelope = output instanceof HandlerResponse response ? response : null;
            if (envelope != null && !ResponseHeaderPolicy.isStatusCodeValid(envelope.statusCode())) {
                String message = "Handler returned invalid statusCode: " + envelope.statusCode();
                log.warn("{} for execution {}", message, effectiveExecutionId);
                failInvocation();
                sendJson(exchange, 500, Map.of(ERROR_KEY, Map.of(
                        "code", OUTPUT_SERIALIZATION_ERROR_CODE, MESSAGE_KEY, message)));
                return;
            }
            Map<String, String> envelopeHeaders = envelope == null
                    ? Map.of() : ResponseHeaderPolicy.filterAllowedHeaders(envelope.headers());
            if (envelope != null && envelope.headers() != null
                    && envelopeHeaders.size() != envelope.headers().size()) {
                log.warn("Dropped response header(s) for execution {}", effectiveExecutionId);
            }

            byte[] outputBody = serializeOutput(envelope == null ? output : envelope.output());
            if (outputBody.length == 0) {
                failInvocation();
                sendJson(exchange, 500, Map.of(ERROR_KEY, Map.of(
                        "code", OUTPUT_TOO_LARGE_CODE,
                        MESSAGE_KEY, OUTPUT_TOO_LARGE_MESSAGE)));
                return;
            }

            metrics.recordInvocation(functionName);

            if (isColdStart) markColdStart(exchange, initDurationMs);
            if (envelope != null) {
                envelopeHeaders.forEach((name, value) -> exchange.getResponseHeaders().set(name, value));
                exchange.getResponseHeaders().set("X-NanoFaaS-Function-Status", "true");
                if (envelope.encoding() != null) {
                    exchange.getResponseHeaders().set("X-NanoFaaS-Encoding", envelope.encoding());
                }
            }
            sendJsonBytes(exchange, envelope == null ? 200 : envelope.statusCode(), outputBody);
        } catch (TimeoutException _) {
            failInvocation();
            sendJson(exchange, 504, Map.of(
                    ERROR_KEY, Map.of("code", "HANDLER_TIMEOUT", MESSAGE_KEY, "Handler exceeded configured timeout")));
        } catch (InterruptedException _) {
            failInvocation();
            exchange.close();
            Thread.currentThread().interrupt();
        } catch (RuntimeStoppingException _) {
            sendStopping(exchange);
        } catch (HandlerSaturatedException _) {
            sendRetryable(exchange, "RUNTIME_HANDLER_SATURATED", "Runtime handler capacity exhausted");
        } catch (Exception ex) {
            handleHandlerFailure(ex, exchange, effectiveExecutionId);
        } finally {
            metrics.observeDuration(functionName, (System.nanoTime() - startNanos) / 1_000_000_000.0);
            metrics.decInFlight(functionName);
            if (previousLogContext == null) org.slf4j.MDC.clear(); else org.slf4j.MDC.setContextMap(previousLogContext);
        }
    }

    private void handleHandlerFailure(Exception ex, HttpExchange exchange, String effectiveExecutionId)
            throws IOException {
        log.error("Handler error for execution {}: {}", effectiveExecutionId, ex.getMessage(), ex);
        metrics.recordInvocation(functionName);
        metrics.recordError(functionName);

        sendJson(exchange, 500, Map.of(ERROR_KEY, Map.of("code", "HANDLER_ERROR",
                MESSAGE_KEY, ex.getMessage() != null ? ex.getMessage() : "Internal error")));
    }

    /** The parsed request, or null once an error response was sent. */
    private InvocationRequest readRequest(HttpExchange exchange) throws IOException, InterruptedException {
        InputStream requestBody = exchange.getRequestBody();
        FutureTask<InvocationRequest> read = new FutureTask<>(() -> {
            try {
                return invocationReader.readValue(new LimitedInputStream(requestBody, limits.maxInputBytes));
            } finally {
                // Cleanup must run on the interrupted reader: coordinator-side close
                // can drain an upload before the reader has reached socket I/O.
                closeQuietly(requestBody);
            }
        });
        Thread reader = Thread.ofVirtual().name("nanofaas-lite-body-reader").start(read);
        boolean timedOut = false;
        try {
            try {
                InvocationRequest request = read.get(limits.bodyReadTimeoutMs, TimeUnit.MILLISECONDS);
                if (request == null) return rejectInvalidRequest(exchange, "Request body must be a JSON object");
                return request;
            } catch (ExecutionException ex) {
                if (ex.getCause() instanceof IOException io) throw io;
                if (ex.getCause() instanceof RuntimeException runtime) throw runtime;
                throw new IOException("Runtime request body read failed", ex.getCause());
            }
        } catch (TimeoutException _) {
            timedOut = true;
            // HttpServer input close can drain an incomplete upload. Flush the response
            // first, then interrupt the reader to close its blocking SocketChannel.
            // Keep the admission reservation until the physical reader has returned.
            exchange.getResponseHeaders().set("Connection", "close");
            byte[] bytes = objectMapper.writeValueAsBytes(Map.of(ERROR_KEY, Map.of(
                    "code", "RUNTIME_BODY_READ_TIMEOUT", MESSAGE_KEY, "Runtime request body read timed out")));
            sendJsonBytes(exchange, 408, bytes, false);
            return null;
        } catch (PayloadTooLargeException _) {
            sendJson(exchange, 413, Map.of(ERROR_KEY, Map.of(
                    "code", "RUNTIME_INPUT_TOO_LARGE",
                    MESSAGE_KEY, "Runtime input exceeds configured byte limit")));
            return null;
        } catch (JsonProcessingException _) {
            return rejectInvalidRequest(exchange, "Request body must be valid JSON");
        } finally {
            reader.interrupt();
            reader.join();
            if (timedOut) exchange.close();
        }
    }

    private InvocationRequest rejectInvalidRequest(HttpExchange exchange, String message) throws IOException {
        metrics.recordInvocation(functionName);
        metrics.recordError(functionName);
        sendJson(exchange, 400, Map.of(ERROR_KEY, Map.of("code", "INVALID_JSON", MESSAGE_KEY, message)));
        return null;
    }

    private Object invokeWithTimeout(InvocationRequest request) throws InterruptedException, TimeoutException {
        RuntimeLimits.Reservation handlerReservation = limits.tryReserveHandler();
        if (handlerReservation == null) throw new HandlerSaturatedException();
        var logContext = org.slf4j.MDC.getCopyOfContextMap();
        FutureTask<Object> task = new FutureTask<>(() -> {
            try (var ignored = it.unimib.datai.nanofaas.logging.LoggingContext.open(logContext)) {
                return functionHandler.handle(request);
            }
        });
        AtomicReference<HandlerWork> workReference = new AtomicReference<>();
        Thread thread = Thread.ofVirtual().unstarted(() -> {
            try {
                task.run();
            } finally {
                synchronized (handlerLifecycle) {
                    activeHandlers.remove(workReference.get());
                    handlerLifecycle.notifyAll();
                }
                handlerReservation.close();
            }
        });
        HandlerWork work = new HandlerWork(task, thread);
        workReference.set(work);
        synchronized (handlerLifecycle) {
            if (!accepting) {
                handlerReservation.close();
                throw new RuntimeStoppingException();
            }
            activeHandlers.add(work);
        }
        thread.start();
        try {
            return task.get(handlerTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException | InterruptedException ex) {
            task.cancel(true);
            throw ex;
        } catch (ExecutionException ex) {
            if (ex.getCause() instanceof Exception cause) throw sneakyThrow(cause);
            throw new RuntimeException(ex.getCause());
        }
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> RuntimeException sneakyThrow(Throwable t) throws E {
        throw (E) t;
    }

    public Duration configuredShutdownTimeout() {
        return Duration.ofMillis(limits.shutdownTimeoutMs);
    }

    public boolean shutdown(Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        beginStop();
        synchronized (handlerLifecycle) {
            activeHandlers.forEach(HandlerWork::cancel);
            long remaining = deadline - System.nanoTime();
            while (!activeHandlers.isEmpty() && remaining > 0) {
                try {
                    TimeUnit.NANOSECONDS.timedWait(handlerLifecycle, remaining);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                    break;
                }
                remaining = deadline - System.nanoTime();
            }
        }

        synchronized (handlerLifecycle) {
            return activeHandlers.isEmpty();
        }
    }

    public void beginStop() {
        limits.stopAdmission();
        synchronized (handlerLifecycle) {
            accepting = false;
        }
    }

    private boolean isAccepting() {
        synchronized (handlerLifecycle) {
            return accepting;
        }
    }

    private void sendStopping(HttpExchange exchange) throws IOException {
        exchange.getResponseHeaders().set(RETRY_AFTER, "1");
        sendJson(exchange, 503, Map.of(
                ERROR_KEY, Map.of("code", "RUNTIME_STOPPING", MESSAGE_KEY, "Runtime is stopping")));
    }

    private void sendRetryable(HttpExchange exchange, String code, String message) throws IOException {
        exchange.getResponseHeaders().set(RETRY_AFTER, "1");
        sendJson(exchange, 429, Map.of(ERROR_KEY, Map.of("code", code, MESSAGE_KEY, message)));
    }

    private void sendJson(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] bytes = objectMapper.writeValueAsBytes(body);
        sendJsonBytes(exchange, status, bytes);
    }

    private void sendJsonBytes(HttpExchange exchange, int status, byte[] bytes) throws IOException {
        sendJsonBytes(exchange, status, bytes, true);
    }

    private void sendJsonBytes(HttpExchange exchange, int status, byte[] bytes, boolean closeExchange) throws IOException {
        // A Content-Type chosen by a HandlerResponse wins; the body stays the JSON serialization.
        if (!exchange.getResponseHeaders().containsKey("Content-Type")) {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
        }
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        if (closeExchange) exchange.close();
        else exchange.getResponseBody().flush();
    }

    private record HandlerWork(FutureTask<?> task, Thread thread) {
        private void cancel() {
            task.cancel(true);
            thread.interrupt();
        }
    }

    private String executionIdOf(HttpExchange exchange) {
        String headerExecutionId = exchange.getRequestHeaders().getFirst("X-Execution-Id");
        return headerExecutionId != null && !headerExecutionId.isBlank() ? headerExecutionId : envExecutionId;
    }

    /** Whether the invocation may read its body; false once a rejection was sent. */
    private boolean admit(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(405, -1);
            exchange.close();
            return false;
        }
        if (!isAccepting()) {
            sendStopping(exchange);
            return false;
        }
        if (limits.handlerCapacityExhausted()) {
            sendRetryable(exchange, "RUNTIME_HANDLER_SATURATED", "Runtime handler capacity exhausted");
            return false;
        }
        return true;
    }

    /** The serialized output, or an empty array when it exceeds the output limit (JSON is never empty). */
    private byte[] serializeOutput(Object output) {
        try {
            return boundedJson.serialize(output, limits.maxOutputBytes);
        } catch (BoundedJson.PayloadTooLargeException _) {
            return new byte[0];
        }
    }

    private void failInvocation() {
        metrics.recordInvocation(functionName);
        metrics.recordError(functionName);
    }

    private static void markColdStart(HttpExchange exchange, long initDurationMs) {
        exchange.getResponseHeaders().set("X-Cold-Start", "true");
        exchange.getResponseHeaders().set("X-Init-Duration-Ms", String.valueOf(initDurationMs));
    }

    private static void closeQuietly(InputStream stream) {
        try {
            stream.close();
        } catch (IOException _) {
            // Best effort on the reader: cancellation may already have closed the channel.
        }
    }

    private static final class LimitedInputStream extends FilterInputStream {
        private final long limit;
        private long read;
        private LimitedInputStream(InputStream in, long limit) { super(in); this.limit = limit; }
        @Override public int read() throws IOException {
            int value = super.read();
            if (value >= 0 && ++read > limit) throw new PayloadTooLargeException();
            return value;
        }
        @Override public int read(byte[] bytes, int offset, int length) throws IOException {
            int count = super.read(bytes, offset, (int) Math.min(length, limit - read + 1));
            if (count > 0) {
                read += count;
                if (read > limit) throw new PayloadTooLargeException();
            }
            return count;
        }
    }

    private static final class PayloadTooLargeException extends IOException { }
    private static final class HandlerSaturatedException extends RuntimeException { }

    private static final class RuntimeStoppingException extends RuntimeException {
    }
}
