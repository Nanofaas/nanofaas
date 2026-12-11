package it.unimib.datai.nanofaas.sdk.runtime;

import static it.unimib.datai.nanofaas.common.logging.LogSanitizer.singleLine;

import tools.jackson.databind.JsonNode;
import it.unimib.datai.nanofaas.common.model.InvocationRequest;
import it.unimib.datai.nanofaas.common.runtime.FunctionHandler;
import it.unimib.datai.nanofaas.common.runtime.HandlerResponse;
import it.unimib.datai.nanofaas.common.runtime.ResponseHeaderPolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;

/**
 * Handles the control-plane invoke request for a single function execution.
 *
 * <p>The control plane calls {@code /invoke}; this controller resolves the effective execution and
 * trace context, rejects requests that arrive without an execution identifier, tracks cold-start
 * state, dispatches the active handler, and returns the result in the HTTP response. Warm invocations
 * never post a completion callback.</p>
 */
@RestController
public class InvokeController {
    private static final Logger log = LoggerFactory.getLogger(InvokeController.class);
    private static final String DEFAULT_HANDLER_ERROR_MESSAGE = "Handler execution failed";
    private static final String ERROR_KEY = "error";
    private static final String RETRY_AFTER = "Retry-After";
    private static final String RUNTIME_STOPPING_MESSAGE = "Runtime is stopping";
    private static final String RUNTIME_STOPPING_CODE = "RUNTIME_STOPPING";
    private static final String MESSAGE_KEY = "message";
    private static final String OUTPUT_SERIALIZATION_ERROR_CODE = "OUTPUT_SERIALIZATION_ERROR";
    private static final String OUTPUT_TOO_LARGE_CODE = "RUNTIME_OUTPUT_TOO_LARGE";
    private static final String OUTPUT_TOO_LARGE_MESSAGE = "Runtime output exceeds configured byte limit";

    private final HandlerRegistry handlerRegistry;
    private final InvocationRuntimeContextResolver runtimeContextResolver;
    private final ColdStartTracker coldStartTracker;
    private final HandlerExecutor handlerExecutor;
    private final RuntimePayloadLimits payloadLimits;

    @Autowired
    public InvokeController(
            HandlerRegistry handlerRegistry,
            InvocationRuntimeContextResolver runtimeContextResolver,
            ColdStartTracker coldStartTracker,
            HandlerExecutor handlerExecutor,
            RuntimePayloadLimits payloadLimits) {
        this.handlerRegistry = handlerRegistry;
        this.runtimeContextResolver = runtimeContextResolver;
        this.coldStartTracker = coldStartTracker;
        this.handlerExecutor = handlerExecutor;
        this.payloadLimits = payloadLimits;
    }

    public InvokeController(HandlerRegistry handlerRegistry,
                            InvocationRuntimeContextResolver runtimeContextResolver,
                            ColdStartTracker coldStartTracker, HandlerExecutor handlerExecutor) {
        this(handlerRegistry, runtimeContextResolver, coldStartTracker, handlerExecutor,
                new RuntimePayloadLimits(tools.jackson.databind.json.JsonMapper.builder().build(), 1024 * 1024));
    }

    /** A syntactically malformed body is rejected before the handler, with or without an execution ID. */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Object> malformedInvocation(HttpMessageNotReadableException ex) {
        return ResponseEntity.badRequest().body(errorBody("INVALID_JSON", "Invocation body is not valid JSON"));
    }

    @PostMapping("/invoke")
    public ResponseEntity<Object> invoke(
            @RequestBody InvocationRequest request,
            @RequestHeader(value = "X-Execution-Id", required = false) String headerExecutionId,
            @RequestHeader(value = "X-Trace-Id", required = false) String traceId,
            @RequestHeader(value = "X-Dispatch-Attempt", required = false) String dispatchAttempt) {

        InvocationRuntimeContext runtimeContext = runtimeContextResolver.resolve(headerExecutionId, traceId);
        String effectiveExecutionId = runtimeContext.executionId();

        if (effectiveExecutionId == null || effectiveExecutionId.isBlank()) {
            log.error("No execution ID provided (header or ENV)");
            return ResponseEntity.badRequest()
                    .body(Map.of(ERROR_KEY, "Execution ID not configured"));
        }

        try {
            handlerExecutor.checkAvailability();
        } catch (RuntimeStoppingException _) {
            return ResponseEntity.status(503).header(RETRY_AFTER, "1")
                    .body(errorBody(RUNTIME_STOPPING_CODE, RUNTIME_STOPPING_MESSAGE));
        } catch (HandlerSaturatedException _) {
            return ResponseEntity.status(429).header(RETRY_AFTER, "1")
                    .body(errorBody("RUNTIME_HANDLER_SATURATED", "Runtime handler capacity exhausted"));
        }

        boolean isColdStart = coldStartTracker.firstInvocation();
        coldStartTracker.markFirstRequestArrival(); // idempotente: solo la prima chiamata ha effetto

        try {
            FunctionHandler handler = handlerRegistry.resolve();
            Object rawOutput = handlerExecutor.execute(handler, request);
            return buildSuccessResponse(rawOutput, effectiveExecutionId, isColdStart);
        } catch (OutputSerializationException ex) {
            String errorMessage = ex.getMessage();
            log.error("Handler output serialization failed for execution {}: {}",
                    singleLine(effectiveExecutionId), singleLine(errorMessage), ex);
            return ResponseEntity.status(500)
                    .body(errorBody(OUTPUT_SERIALIZATION_ERROR_CODE, errorMessage));
        } catch (HandlerSaturatedException _) {
            return ResponseEntity.status(429)
                    .header(RETRY_AFTER, "1")
                    .body(Map.of(ERROR_KEY, Map.of(
                            "code", "RUNTIME_HANDLER_SATURATED",
                            MESSAGE_KEY, "Runtime handler capacity exhausted")));
        } catch (RuntimeStoppingException _) {
            return ResponseEntity.status(503)
                    .header(RETRY_AFTER, "1")
                    .body(Map.of(ERROR_KEY, Map.of(
                            "code", RUNTIME_STOPPING_CODE, MESSAGE_KEY, RUNTIME_STOPPING_MESSAGE)));
        } catch (TimeoutException _) {
            log.error("Handler timed out for execution {}", singleLine(effectiveExecutionId));
            return ResponseEntity.status(504).body(errorBody(
                    "HANDLER_TIMEOUT", "Handler exceeded configured timeout"));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new InvocationCancelledException(ex);
        } catch (Exception ex) {
            return handleHandlerFailure(ex, effectiveExecutionId);
        }
    }

    private ResponseEntity<Object> buildSuccessResponse(Object rawOutput, String executionId,
                                                          boolean isColdStart) {
        int statusCode = 200;
        Map<String, String> allowedHeaders = Map.of();
        String encoding = null;
        Object outputForSerialization = rawOutput;
        boolean isEnvelope = false;

        if (rawOutput instanceof HandlerResponse(var envelopeOutput, var envelopeStatus,
                                                  var envelopeHeaders, var envelopeEncoding)) {
            if (ResponseHeaderPolicy.isStatusCodeValid(envelopeStatus)) {
                statusCode = envelopeStatus;
                allowedHeaders = ResponseHeaderPolicy.filterAllowedHeaders(envelopeHeaders);
                warnOnDroppedHeaders(envelopeHeaders, allowedHeaders, executionId);
                encoding = envelopeEncoding;
                outputForSerialization = envelopeOutput;
                isEnvelope = true;
            } else {
                log.warn("Handler returned invalid statusCode {} for execution {}, treating as platform error",
                        envelopeStatus, singleLine(executionId)); // NOSONAR (java:S2629): warn/error logging is always on; singleLine is a bounded sanitizer
                return ResponseEntity.status(500)
                        .body(errorBody(OUTPUT_SERIALIZATION_ERROR_CODE,
                                "Handler returned invalid statusCode: " + envelopeStatus));
            }
        }

        final JsonNode output;
        try {
            output = payloadLimits.normalize(outputForSerialization);
        } catch (BoundedJson.PayloadTooLargeException _) {
            return ResponseEntity.status(500).body(errorBody(OUTPUT_TOO_LARGE_CODE, OUTPUT_TOO_LARGE_MESSAGE));
        }

        ResponseEntity.BodyBuilder responseBuilder = ResponseEntity.status(statusCode);
        allowedHeaders.forEach(responseBuilder::header);
        if (isEnvelope) {
            responseBuilder.header("X-NanoFaaS-Function-Status", "true");
            if (encoding != null) {
                responseBuilder.header("X-NanoFaaS-Encoding", encoding);
            }
        }
        if (isColdStart) {
            responseBuilder.header("X-Cold-Start", "true");
            responseBuilder.header("X-Init-Duration-Ms", String.valueOf(coldStartTracker.initDurationMs()));
        }
        // A handler Content-Type selects StringHttpMessageConverter; the string stays JSON
        // (including quotes for scalar output).
        boolean hasContentType = allowedHeaders.keySet().stream()
                .anyMatch("content-type"::equalsIgnoreCase);
        return responseBuilder.body(hasContentType ? output.toString() : output);
    }

    private void warnOnDroppedHeaders(Map<String, String> rawHeaders, Map<String, String> allowedHeaders,
                                       String executionId) {
        if (rawHeaders == null || rawHeaders.size() == allowedHeaders.size()) {
            return;
        }
        List<String> dropped = rawHeaders.keySet().stream()
                .filter(key -> !allowedHeaders.containsKey(key))
                .toList();
        if (!dropped.isEmpty()) {
            log.warn("Dropped response header(s) {} for execution {}",
                    singleLine(dropped), singleLine(executionId)); // NOSONAR (java:S2629): warn/error logging is always on; singleLine is a bounded sanitizer
        }
    }

    private ResponseEntity<Object> handleHandlerFailure(Exception ex, String effectiveExecutionId) {
        String errorMessage = handlerErrorMessage(ex);
        log.error("Handler error for execution {}: {}",
                singleLine(effectiveExecutionId), singleLine(errorMessage), ex); // NOSONAR (java:S2629): warn/error logging is always on; singleLine is a bounded sanitizer

        return ResponseEntity.status(500)
                .body(errorBody("HANDLER_ERROR", errorMessage));
    }

    private static Map<String, Object> errorBody(String code, String message) {
        return Map.of(ERROR_KEY, Map.of("code", code, MESSAGE_KEY, message));
    }

    public ResponseEntity<Object> invoke(
            InvocationRequest request,
            String headerExecutionId,
            String traceId) {
        return invoke(request, headerExecutionId, traceId, null);
    }

    private static String handlerErrorMessage(Exception ex) {
        String message = ex.getMessage();
        return (message == null || message.isBlank()) ? DEFAULT_HANDLER_ERROR_MESSAGE : message;
    }
}
