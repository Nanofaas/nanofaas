package it.unimib.datai.nanofaas.sdk.lite.handler;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import it.unimib.datai.nanofaas.common.model.InvocationRequest;
import it.unimib.datai.nanofaas.common.model.InvocationResult;
import it.unimib.datai.nanofaas.common.runtime.FunctionHandler;
import it.unimib.datai.nanofaas.common.runtime.HandlerResponse;
import it.unimib.datai.nanofaas.common.runtime.ResponseHeaderPolicy;
import it.unimib.datai.nanofaas.sdk.lite.FunctionContext;
import it.unimib.datai.nanofaas.sdk.lite.callback.CallbackClient;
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
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

@SuppressWarnings("EmptyCatch") // Closing a timed-out request body is best-effort.
public final class InvokeHandler implements HttpHandler {
    private static final Logger log = LoggerFactory.getLogger(InvokeHandler.class);
    private static final String ERROR_KEY = "error";
    private static final AtomicInteger CALLBACK_THREAD_COUNTER = new AtomicInteger();
    private static final String OUTPUT_TOO_LARGE_CODE = "RUNTIME_OUTPUT_TOO_LARGE";
    private static final String OUTPUT_TOO_LARGE_MESSAGE = "Runtime output exceeds configured byte limit";
    private static final String OUTPUT_SERIALIZATION_ERROR_CODE = "OUTPUT_SERIALIZATION_ERROR";
    private static final String MESSAGE_KEY = "message";
    private static final String RETRY_AFTER = "Retry-After";
    private final FunctionHandler functionHandler;
    private final CallbackClient callbackClient;
    private final RuntimeMetrics metrics;
    private final ObjectMapper objectMapper;
    private final ObjectReader invocationReader;
    private final String functionName;
    private final String envExecutionId;
    private final ThreadPoolExecutor callbackExecutor;
    private final boolean ownsCallbackExecutor;
    private final long handlerTimeoutMs;
    private final RuntimeLimits limits;
    private final BoundedJson boundedJson;
    private final Object handlerLifecycle = new Object();
    private final Set<HandlerWork> activeHandlers = new HashSet<>();
    private boolean accepting = true;
    private final long containerStartNanos = System.nanoTime();
    private final AtomicBoolean firstInvocation = new AtomicBoolean(true);

    public InvokeHandler(FunctionHandler functionHandler, CallbackClient callbackClient,
                         RuntimeMetrics metrics, ObjectMapper objectMapper, String functionName) {
        this(functionHandler, callbackClient, metrics, objectMapper, functionName,
                newCallbackExecutor(), setting("nanofaas.handler.timeout.ms", "NANOFAAS_HANDLER_TIMEOUT", 30_000),
                true, RuntimeLimits.fromSettings());
    }

    InvokeHandler(FunctionHandler functionHandler, CallbackClient callbackClient,
                  RuntimeMetrics metrics, ObjectMapper objectMapper, String functionName,
                  ThreadPoolExecutor callbackExecutor, long handlerTimeoutMs) {
        this(functionHandler, callbackClient, metrics, objectMapper, functionName,
                callbackExecutor, handlerTimeoutMs, false, RuntimeLimits.fromSettings());
    }

    InvokeHandler(FunctionHandler functionHandler, CallbackClient callbackClient, // NOSONAR (java:S107): composition constructor; each argument is an injected collaborator or limit
                  RuntimeMetrics metrics, ObjectMapper objectMapper, String functionName,
                  ThreadPoolExecutor callbackExecutor, long handlerTimeoutMs, RuntimeLimits limits) {
        this(functionHandler, callbackClient, metrics, objectMapper, functionName,
                callbackExecutor, handlerTimeoutMs, false, limits);
    }

    InvokeHandler(FunctionHandler functionHandler, CallbackClient callbackClient, // NOSONAR (java:S107): composition constructor; each argument is an injected collaborator or limit
                  RuntimeMetrics metrics, ObjectMapper objectMapper, String functionName,
                  ThreadPoolExecutor callbackExecutor, long handlerTimeoutMs, RuntimeLimits limits,
                  boolean ownsCallbackExecutor) {
        this(functionHandler, callbackClient, metrics, objectMapper, functionName,
                callbackExecutor, handlerTimeoutMs, ownsCallbackExecutor, limits);
    }

    private InvokeHandler(FunctionHandler functionHandler, CallbackClient callbackClient, // NOSONAR (java:S107): composition constructor; each argument is an injected collaborator or limit
                          RuntimeMetrics metrics, ObjectMapper objectMapper, String functionName,
                          ThreadPoolExecutor callbackExecutor, long handlerTimeoutMs,
                          boolean ownsCallbackExecutor, RuntimeLimits limits) {
        this.functionHandler = functionHandler;
        this.callbackClient = callbackClient;
        this.metrics = metrics;
        this.objectMapper = objectMapper;
        this.invocationReader = objectMapper.readerFor(InvocationRequest.class)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.functionName = functionName;
        this.envExecutionId = System.getenv("EXECUTION_ID");
        this.callbackExecutor = callbackExecutor;
        this.ownsCallbackExecutor = ownsCallbackExecutor;
        this.handlerTimeoutMs = handlerTimeoutMs;
        this.limits = limits;
        this.boundedJson = new BoundedJson(objectMapper);
    }

    private static ThreadPoolExecutor newCallbackExecutor() {
        int workers = setting("nanofaas.callback.worker.count", "NANOFAAS_CALLBACK_WORKER_COUNT", 2);
        int capacity = setting("nanofaas.callback.queue.capacity", "NANOFAAS_CALLBACK_QUEUE_CAPACITY", 128);
        return new ThreadPoolExecutor(workers, workers, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(capacity), runnable -> {
                    Thread thread = new Thread(runnable,
                            "nanofaas-lite-callback-" + CALLBACK_THREAD_COUNTER.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                },
                new ThreadPoolExecutor.AbortPolicy());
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
        RuntimeLimits.Reservation callbackReservation = admit(exchange, effectiveExecutionId);
        if (callbackReservation == null) {
            return;
        }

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
            ReadRequestResult readResult = readRequest(
                    exchange, callbackReservation, effectiveExecutionId, traceId, dispatchAttempt);
            if (readResult.reservationConsumed()) callbackReservation = null;
            if (readResult.request() == null) {
                return;
            }
            Object output = invokeWithTimeout(readResult.request());

            // Same envelope semantics as the Java SDK's InvokeController: a HandlerResponse is the
            // function deciding its own status, headers and encoding, not a value to serialize.
            HandlerResponse envelope = output instanceof HandlerResponse response ? response : null;
            if (envelope != null && !ResponseHeaderPolicy.isStatusCodeValid(envelope.statusCode())) {
                String message = "Handler returned invalid statusCode: " + envelope.statusCode();
                log.warn("{} for execution {}", message, effectiveExecutionId);
                failInvocation(callbackReservation, effectiveExecutionId,
                        InvocationResult.error(OUTPUT_SERIALIZATION_ERROR_CODE, message), traceId, dispatchAttempt);
                callbackReservation = null;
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
                failInvocation(callbackReservation, effectiveExecutionId, InvocationResult.error(
                        OUTPUT_TOO_LARGE_CODE, OUTPUT_TOO_LARGE_MESSAGE), traceId, dispatchAttempt);
                callbackReservation = null;
                sendJson(exchange, 500, Map.of(ERROR_KEY, Map.of(
                        "code", OUTPUT_TOO_LARGE_CODE,
                        MESSAGE_KEY, OUTPUT_TOO_LARGE_MESSAGE)));
                return;
            }

            metrics.recordInvocation(functionName);

            Object callbackOutput = objectMapper.readTree(outputBody);
            CallbackHandoff handoff = dispatchCallback(callbackReservation, effectiveExecutionId,
                    envelope == null
                            ? InvocationResult.success(callbackOutput)
                            : InvocationResult.successWithEnvelope(callbackOutput, envelope.statusCode(),
                                    envelopeHeaders, envelope.encoding()),
                    traceId, dispatchAttempt);
            callbackReservation = null;
            if (handoff != CallbackHandoff.ACCEPTED) {
                sendCallbackHandoffFailure(exchange, handoff);
                return;
            }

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
            failInvocation(callbackReservation, effectiveExecutionId,
                    InvocationResult.error("HANDLER_TIMEOUT", "Handler exceeded configured timeout"),
                    traceId, dispatchAttempt);
            callbackReservation = null;
            sendJson(exchange, 504, Map.of(
                    ERROR_KEY, Map.of("code", "HANDLER_TIMEOUT", MESSAGE_KEY, "Handler exceeded configured timeout")));
        } catch (InterruptedException _) {
            failInvocation(callbackReservation, effectiveExecutionId,
                    InvocationResult.error("INVOCATION_CANCELLED", "Invocation cancelled"),
                    traceId, dispatchAttempt);
            callbackReservation = null;
            exchange.close();
            Thread.currentThread().interrupt();
        } catch (RuntimeStoppingException _) {
            sendStopping(exchange);
        } catch (HandlerSaturatedException _) {
            sendRetryable(exchange, "RUNTIME_HANDLER_SATURATED", "Runtime handler capacity exhausted");
        } catch (Exception ex) {
            handleHandlerFailure(ex, exchange, callbackReservation,
                    effectiveExecutionId, traceId, dispatchAttempt);
            callbackReservation = null;
        } finally {
            if (callbackReservation != null) callbackReservation.close();
            metrics.observeDuration(functionName, (System.nanoTime() - startNanos) / 1_000_000_000.0);
            metrics.decInFlight(functionName);
            if (previousLogContext == null) org.slf4j.MDC.clear(); else org.slf4j.MDC.setContextMap(previousLogContext);
        }
    }

    private void handleHandlerFailure(Exception ex, HttpExchange exchange,
                                      RuntimeLimits.Reservation callbackReservation, String effectiveExecutionId,
                                      String traceId, String dispatchAttempt) throws IOException {
        log.error("Handler error for execution {}: {}", effectiveExecutionId, ex.getMessage(), ex);
        metrics.recordInvocation(functionName);
        metrics.recordError(functionName);

        dispatchCallback(callbackReservation, effectiveExecutionId,
                InvocationResult.error("HANDLER_ERROR", ex.getMessage()), traceId, dispatchAttempt);

        sendJson(exchange, 500, Map.of(ERROR_KEY, Map.of("code", "HANDLER_ERROR",
                MESSAGE_KEY, ex.getMessage() != null ? ex.getMessage() : "Internal error")));
    }

    private ReadRequestResult readRequest(HttpExchange exchange, RuntimeLimits.Reservation callbackReservation,
                                          String executionId, String traceId,
                                          String dispatchAttempt) throws IOException, InterruptedException {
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
                if (request == null) {
                    return rejectInvalidRequest(exchange, callbackReservation, executionId, traceId,
                            dispatchAttempt, "Request body must be a JSON object");
                }
                return new ReadRequestResult(request, false);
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
            return new ReadRequestResult(null, false);
        } catch (PayloadTooLargeException _) {
            sendJson(exchange, 413, Map.of(ERROR_KEY, Map.of(
                    "code", "RUNTIME_INPUT_TOO_LARGE",
                    MESSAGE_KEY, "Runtime input exceeds configured byte limit")));
            return new ReadRequestResult(null, false);
        } catch (JsonProcessingException _) {
            return rejectInvalidRequest(exchange, callbackReservation, executionId, traceId,
                    dispatchAttempt, "Request body must be valid JSON");
        } finally {
            reader.interrupt();
            reader.join();
            if (timedOut) exchange.close();
        }
    }

    private ReadRequestResult rejectInvalidRequest(HttpExchange exchange, RuntimeLimits.Reservation reservation,
                                                   String executionId, String traceId, String dispatchAttempt,
                                                   String message) throws IOException {
        metrics.recordInvocation(functionName);
        metrics.recordError(functionName);
        dispatchCallback(reservation, executionId, InvocationResult.error("INVALID_JSON", message),
                traceId, dispatchAttempt);
        sendJson(exchange, 400, Map.of(ERROR_KEY, Map.of("code", "INVALID_JSON", MESSAGE_KEY, message)));
        return new ReadRequestResult(null, true);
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

    private CallbackHandoff dispatchCallback(RuntimeLimits.Reservation reservation, String executionId,
                                              InvocationResult result, String traceId, String dispatchAttempt) {
        final byte[] callbackBody;
        try {
            callbackBody = boundedJson.serialize(
                    it.unimib.datai.nanofaas.sdk.lite.callback.CallbackPayload.from(result), limits.maxCallbackBytes);
        } catch (BoundedJson.PayloadTooLargeException _) {
            if (result.success()) {
                dispatchCallback(reservation, executionId, InvocationResult.error(
                        OUTPUT_TOO_LARGE_CODE, OUTPUT_TOO_LARGE_MESSAGE), traceId, dispatchAttempt);
            } else {
                reservation.close();
                metrics.recordCallbackFailure(functionName);
                log.warn("Rejecting oversized error callback for execution {}", executionId);
            }
            return CallbackHandoff.PAYLOAD_TOO_LARGE;
        } catch (BoundedJson.SerializationException ex) {
            reservation.close();
            log.warn("Rejecting unserializable callback for execution {}", executionId, ex);
            return CallbackHandoff.SERIALIZATION_FAILED;
        }
        reservation.shrinkTo(callbackBody.length);
        try {
            callbackExecutor.execute(new CallbackTask(
                    reservation, executionId, callbackBody, traceId, dispatchAttempt));
            return CallbackHandoff.ACCEPTED;
        } catch (RejectedExecutionException _) {
            reservation.close();
            log.warn("Rejecting callback for execution {} because dispatcher queue is full", executionId);
            return CallbackHandoff.SATURATED;
        }
    }

    public void shutdownCallbacks() {
        shutdown(configuredShutdownTimeout());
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

        boolean callbacksDrained = true;
        if (ownsCallbackExecutor) {
            callbackExecutor.shutdown();
            callbacksDrained = awaitCallbacks(deadline);
            if (!callbacksDrained) {
                releaseCancelledCallbacks(callbackExecutor.shutdownNow());
                callbacksDrained = awaitInterruptedCallbacks();
            }
        }
        synchronized (handlerLifecycle) {
            return activeHandlers.isEmpty() && callbacksDrained;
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

    private boolean awaitCallbacks(long deadline) {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
            return callbackExecutor.isTerminated();
        }
        try {
            return callbackExecutor.awaitTermination(remaining, TimeUnit.NANOSECONDS);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private boolean awaitInterruptedCallbacks() {
        boolean interrupted = Thread.interrupted();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(limits.callbackAttemptTimeoutMs);
        try {
            while (!callbackExecutor.isTerminated()) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) return false;
                try {
                    if (callbackExecutor.awaitTermination(remaining, TimeUnit.NANOSECONDS)) return true;
                } catch (InterruptedException _) {
                    interrupted = true;
                }
            }
            return true;
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private static void releaseCancelledCallbacks(List<Runnable> cancelled) {
        cancelled.forEach(runnable -> {
            if (runnable instanceof CallbackTask task) task.release();
        });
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

    private void sendCallbackHandoffFailure(HttpExchange exchange, CallbackHandoff handoff) throws IOException {
        if (handoff == CallbackHandoff.SATURATED) {
            exchange.getResponseHeaders().set(RETRY_AFTER, "1");
            sendJson(exchange, 503, Map.of(ERROR_KEY, Map.of(
                    "code", "RUNTIME_STOPPING", MESSAGE_KEY, "Runtime callback handoff failed")));
            return;
        }
        String code = handoff == CallbackHandoff.PAYLOAD_TOO_LARGE
                ? OUTPUT_TOO_LARGE_CODE
                : OUTPUT_SERIALIZATION_ERROR_CODE;
        String message = handoff == CallbackHandoff.PAYLOAD_TOO_LARGE
                ? OUTPUT_TOO_LARGE_MESSAGE
                : "Runtime callback handoff failed";
        sendJson(exchange, 500, Map.of(ERROR_KEY, Map.of(
                "code", code, MESSAGE_KEY, message)));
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

    /** The callback reservation of an admitted invocation, or null once a rejection was sent. */
    private RuntimeLimits.Reservation admit(HttpExchange exchange, String executionId) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(405, -1);
            exchange.close();
            return null;
        }
        if (!isAccepting()) {
            sendStopping(exchange);
            return null;
        }
        if (executionId == null || executionId.isBlank()) {
            log.error("No execution ID provided (header or ENV)");
            sendJson(exchange, 400, Map.of(ERROR_KEY, "Execution ID not configured"));
            return null;
        }
        if (limits.handlerCapacityExhausted()) {
            sendRetryable(exchange, "RUNTIME_HANDLER_SATURATED", "Runtime handler capacity exhausted");
            return null;
        }
        RuntimeLimits.Reservation callbackReservation = limits.tryReserveCallback();
        if (callbackReservation == null) {
            sendRetryable(exchange, "RUNTIME_CALLBACK_SATURATED", "Runtime callback capacity exhausted");
        }
        return callbackReservation;
    }

    /** The serialized output, or an empty array when it exceeds the output limit (JSON is never empty). */
    private byte[] serializeOutput(Object output) {
        try {
            return boundedJson.serialize(output, limits.maxOutputBytes);
        } catch (BoundedJson.PayloadTooLargeException _) {
            return new byte[0];
        }
    }

    private void failInvocation(RuntimeLimits.Reservation callbackReservation, String executionId,
                                InvocationResult error, String traceId, String dispatchAttempt) {
        metrics.recordInvocation(functionName);
        metrics.recordError(functionName);
        dispatchCallback(callbackReservation, executionId, error, traceId, dispatchAttempt);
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

    private record ReadRequestResult(InvocationRequest request, boolean reservationConsumed) { }

    private enum CallbackHandoff {
        ACCEPTED,
        PAYLOAD_TOO_LARGE,
        SERIALIZATION_FAILED,
        SATURATED
    }

    private final class CallbackTask implements Runnable {
        private final java.util.Map<String, String> logContext;
        private final RuntimeLimits.Reservation reservation;
        private final String executionId;
        private final byte[] body;
        private final String traceId;
        private final String dispatchAttempt;
        private CallbackTask(RuntimeLimits.Reservation reservation, String executionId, byte[] body,
                             String traceId, String dispatchAttempt) {
            this.reservation = reservation;
            this.executionId = executionId;
            this.body = body;
            this.traceId = traceId;
            this.dispatchAttempt = dispatchAttempt;
            var context = new java.util.HashMap<String, String>();
            context.put("functionName", functionName);
            if (executionId != null) context.put("executionId", executionId);
            if (traceId != null) context.put("traceId", traceId);
            if (dispatchAttempt != null) context.put("attempt", dispatchAttempt);
            this.logContext = java.util.Map.copyOf(context);
        }
        @Override public void run() {
            try (var ignored = it.unimib.datai.nanofaas.logging.LoggingContext.open(logContext)) {
                if (!callbackClient.sendSerializedResult(executionId, body, traceId, dispatchAttempt)) {
                    metrics.recordCallbackFailure(functionName);
                }
            } finally {
                release();
            }
        }
        private void release() { reservation.close(); }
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
