package it.unimib.datai.nanofaas.controlplane.dispatch;

import io.netty.handler.timeout.ReadTimeoutException;
import it.unimib.datai.nanofaas.common.model.ErrorInfo;
import it.unimib.datai.nanofaas.common.model.InvocationResult;
import it.unimib.datai.nanofaas.common.runtime.ResponseHeaderPolicy;
import it.unimib.datai.nanofaas.controlplane.deployment.ManagedInvocationTarget;
import it.unimib.datai.nanofaas.controlplane.json.RawJsonReader;
import it.unimib.datai.nanofaas.controlplane.scheduler.InvocationTask;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClientRequest;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
public class ExternalDispatcher implements Dispatcher {
    private static final Logger LOG = LoggerFactory.getLogger(ExternalDispatcher.class);
    // ponytail: plain JsonMapper (not the app's configured Spring ObjectMapper bean) — this
    // is a narrow re-decode of a response body whose Content-Type label lied about its actual
    // JSON encoding; not worth widening the constructor for. Revisit if a custom Jackson
    // module is ever required for envelope bodies.
    private static final JsonMapper JSON_FALLBACK_MAPPER = JsonMapper.shared();

    private final WebClient webClient;
    private final Clock clock;

    @Autowired
    public ExternalDispatcher(WebClient webClient) {
        this(webClient, Clock.systemUTC());
    }

    ExternalDispatcher(WebClient webClient, Clock clock) {
        this.webClient = webClient;
        this.clock = clock;
    }

    @Override
    public CompletableFuture<DispatchResult> dispatch(InvocationTask task) {
        return dispatch(task, null);
    }

    public CompletableFuture<DispatchResult> dispatch(InvocationTask task, ManagedInvocationTarget target) {
        InvocationLogs.event(LOG, task, "dispatch-external-started");
        long timeoutMs = task.functionSpec().timeoutMs();
        Duration timeout = Duration.ofMillis(timeoutMs);
        AtomicBoolean released = new AtomicBoolean();
        Runnable release = () -> { if (target != null && released.compareAndSet(false, true)) target.close(); };
        return Mono.defer(() -> target == null ? send(task, null)
                        : Mono.fromCompletionStage(target.ready()).then(Mono.defer(() -> send(task, target))))
                // The function's timeout bounds the wait for a replica and for its answer, not the
                // execution check after an answer: what the function said is never lost to it.
                .timeout(timeout)
                .flatMap(result -> target == null || result.result().success() ? Mono.just(result)
                        : Mono.defer(() -> Mono.fromCompletionStage(target.executionEvidence()))
                            .timeout(timeout)
                            .onErrorReturn(false)
                            .map(executed -> new DispatchResult(result.result(), result.coldStart(),
                                    result.initDurationMs(), result.retryNotBefore(), executed)))
                // Release the replica as soon as it has answered (and any execution evidence is
                // in), before the result runs the completion chain behind the returned future.
                // That chain gives the function's capacity back first; released only in
                // doFinally, the replica still looked reserved to the invocation admitted next,
                // which was refused with a 503. doFinally still covers every path that ends
                // without an answer.
                .doOnNext(ignored -> release.run())
                // No replica to send to, or no connection to send on: the same refusal as a
                // reservation the pool could not make at once (DispatcherRouter).
                .onErrorResume(ExternalDispatcher::isRefusal, ex -> Mono.just(
                        DispatchResult.warm(platformFailure(503, "RUNTIME_HANDLER_SATURATED", ex.getMessage(), null))))
                .onErrorResume(ExternalDispatcher::isTimeout, ex -> Mono.just(
                        DispatchResult.warm(platformFailure(504, "EXTERNAL_TIMEOUT", "External request timed out after " + timeoutMs + "ms", null))))
                .onErrorResume(ex -> Mono.just(
                        DispatchResult.warm(platformFailure(502, "EXTERNAL_ERROR", ex.getMessage(), null))))
                .doOnNext(ignored -> InvocationLogs.event(LOG, task, "dispatch-external-completed"))
                .doFinally(ignored -> release.run())
                .toFuture();
    }

    private Mono<DispatchResult> send(InvocationTask task, ManagedInvocationTarget target) {
        String endpoint = target == null ? task.functionSpec().endpointUrl() : target.endpointUrl();
        if (endpoint == null || endpoint.isBlank()) {
            return Mono.just(
                    DispatchResult.warm(InvocationResult.error("EXTERNAL_ENDPOINT_MISSING", "endpointUrl is required for EXTERNAL mode")));
        }

        long timeoutMs = task.functionSpec().timeoutMs();

        WebClient.RequestBodySpec request = webClient.post()
                .uri(endpoint)
                .header("X-Execution-Id", task.executionId())
                .header("X-Dispatch-Attempt", String.valueOf(task.attempt()));

        if (task.traceId() != null) {
            request.header("X-Trace-Id", task.traceId());
        }
        if (task.idempotencyKey() != null) {
            request.header("Idempotency-Key", task.idempotencyKey());
        }

        request.httpRequest(clientHttpRequest -> {
            if (target != null && !target.markDispatched()) {
                throw new RejectedExecutionException("Managed target no longer admissible");
            }
            HttpClientRequest reactorRequest = clientHttpRequest.getNativeRequest();
            reactorRequest.responseTimeout(Duration.ofMillis(timeoutMs));
        });

        return request.bodyValue(task.request())
                .exchangeToMono(response -> {
                    // One adapter for the whole response: asHttpHeaders() was called six
                    // times over the same headers, on every dispatch.
                    HttpHeaders responseHeaders = response.headers().asHttpHeaders();
                    boolean handlerExecuted = false;
                    boolean isCold = "true".equalsIgnoreCase(responseHeaders.getFirst("X-Cold-Start"));
                    Long initMs = parseInitDuration(responseHeaders.getFirst("X-Init-Duration-Ms"));
                    boolean isFunctionDecided = "true".equalsIgnoreCase(
                            responseHeaders.getFirst("X-NanoFaaS-Function-Status"));

                    if (isFunctionDecided) {
                        int statusCode = response.statusCode().value();
                        if (ResponseHeaderPolicy.isStatusCodeValid(statusCode)) {
                            Map<String, String> headers = extractAllowedHeaders(responseHeaders);
                            String encoding = responseHeaders.getFirst("X-NanoFaaS-Encoding");
                            return decodeEnvelopeBody(response)
                                    .map(body -> new DispatchResult(
                                            InvocationResult.successWithEnvelope(body, statusCode, headers, encoding),
                                            isCold, initMs))
                                    .defaultIfEmpty(new DispatchResult(
                                            InvocationResult.successWithEnvelope(null, statusCode, headers, encoding),
                                            isCold, initMs));
                        }
                        // An out-of-range status on a marker-bearing response is not spec-legal
                        // ([200,599] only). Fall through to the platform-error path rather than
                        // trusting it: EXTERNAL/DEPLOYMENT endpoints are arbitrary unauthenticated
                        // URLs, and HTTP's status-line grammar is 3DIGIT, so a misbehaving upstream
                        // can emit one. Covered by
                        // dispatch_functionStatusMarkerWithOutOfRangeStatus_isPlatformErrorNotPassthrough.
                    }

                    if (response.statusCode().is2xxSuccessful()) {
                        return decodeAnswer(response)
                                .map(result -> new DispatchResult(result, isCold, initMs))
                                .defaultIfEmpty(new DispatchResult(InvocationResult.success(null), isCold, initMs));
                    }
                    int status = response.statusCode().value();
                    Instant retryAt = status == 429 || status == 503
                            ? parseRetryAfter(responseHeaders.get("Retry-After"), clock.instant()) : null;
                    return response.bodyToMono(String.class)
                            .defaultIfEmpty(response.statusCode().toString())
                            .map(msg -> new DispatchResult(externalFailure(status, msg, responseHeaders, retryAt),
                                    isCold, initMs, retryAt, handlerExecuted))
                            .onErrorResume(ex -> isTimeout(ex) ? Mono.error(ex) : Mono.just(new DispatchResult(
                                    externalFailure(status, ex.getMessage(), responseHeaders, retryAt),
                                    isCold, initMs, retryAt, handlerExecuted)));
                });
    }

    private static InvocationResult platformFailure(int status, String code, String message, Map<String, String> headers) {
        return new InvocationResult(false, null, new ErrorInfo(code, message), status, headers, null);
    }

    private static InvocationResult externalFailure(int upstreamStatus, String body, HttpHeaders headers, Instant retryAt) {
        int status = switch (upstreamStatus) {
            case 429, 503, 504 -> upstreamStatus;
            default -> 502;
        };
        String code = "EXTERNAL_ERROR";
        String message = body;
        try {
            var error = JSON_FALLBACK_MAPPER.readTree(body == null || body.isBlank() ? "{}" : body).path("error");
            String runtimeCode = error.path("code").asText();
            boolean recognized = upstreamStatus == 429 && ("RUNTIME_HANDLER_SATURATED".equals(runtimeCode)
                    || "RUNTIME_CALLBACK_SATURATED".equals(runtimeCode))
                    || upstreamStatus == 503 && "RUNTIME_STOPPING".equals(runtimeCode);
            if (recognized && error.path("message").isString()) {
                code = runtimeCode;
                message = error.path("message").asText();
            }
        } catch (JacksonException | IllegalArgumentException ignored) {
            // Non-JSON upstream errors retain their original diagnostic body.
        }
        String retryAfter = headers.getFirst("Retry-After");
        Map<String, String> retryHeaders = retryAt == null || retryAfter == null ? null
                : Map.of("Retry-After", retryAfter.trim());
        return platformFailure(status, code, message, retryHeaders);
    }

    private static boolean isTimeout(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof TimeoutException || cause instanceof ReadTimeoutException) {
                return true;
            }
        }
        return false;
    }

    /** WebClient wraps what the connector throws, so the refusal is looked for along the causes. */
    private static boolean isRefusal(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof RejectedExecutionException) {
                return true;
            }
        }
        return false;
    }

    static Instant parseRetryAfter(List<String> values, Instant receivedAt) {
        if (values == null || values.isEmpty()) {
            return null;
        }
        String value = values.getFirst().trim();
        if (value.isEmpty()) {
            return null;
        }
        for (String candidate : values) {
            if (!value.equals(candidate.trim())) {
                return null;
            }
        }
        if (value.chars().allMatch(c -> c >= '0' && c <= '9')) {
            try {
                return receivedAt.plusSeconds(Long.parseLong(value));
            } catch (NumberFormatException | DateTimeException | ArithmeticException overflow) {
                return Instant.MAX;
            }
        }
        HttpHeaders date = new HttpHeaders();
        date.set("Retry-After", value);
        try {
            long epochMillis = date.getFirstDate("Retry-After");
            return epochMillis < 0 ? null : Instant.ofEpochMilli(epochMillis);
        } catch (IllegalArgumentException | DateTimeException invalid) {
            return null;
        }
    }

    private static Long parseInitDuration(String header) {
        if (header == null) {
            return null;
        }
        try {
            return Long.parseLong(header);
        } catch (NumberFormatException _) {
            return null;
        }
    }

    /**
     * The body of a function-decided answer. A handler's {@code Content-Type} is a caller-chosen
     * label, decoupled from the wire encoding: InvokeController always serializes the body as JSON,
     * so it is read once as bytes and parsed as JSON whatever it says. Reading once matters: the
     * Reactor Netty receiver allows a single subscription, so "try one decoder, then another" fails
     * with "Rejecting additional inbound receiver".
     */
    private static Mono<Object> decodeEnvelopeBody(ClientResponse response) {
        return response.bodyToMono(byte[].class)
                .flatMap(body -> Mono.justOrEmpty(decodeJson(body, true)));
    }

    /**
     * A plain 2xx answer. JSON is decoded, and a malformed body is an error (the outer
     * onErrorResume makes it EXTERNAL_ERROR), never success with no output. Plain text stays a
     * string. Anything else is the function's answer all the same: its bytes travel as base64
     * with the Content-Type they came with, as a binary handler result does.
     */
    private static Mono<InvocationResult> decodeAnswer(ClientResponse response) {
        Optional<MediaType> declared = response.headers().contentType();
        if (declared.filter(ExternalDispatcher::isJson).isPresent()) {
            return response.bodyToMono(byte[].class)
                    .flatMap(body -> Mono.justOrEmpty(decodeJson(body, false)))
                    .map(InvocationResult::success);
        }
        if (declared.filter(MediaType.TEXT_PLAIN::isCompatibleWith).isPresent()) {
            return response.bodyToMono(String.class).map(InvocationResult::success);
        }
        Map<String, String> headers = declared.map(type -> Map.of(HttpHeaders.CONTENT_TYPE, type.toString())).orElse(null);
        return response.bodyToMono(byte[].class)
                .map(body -> InvocationResult.successWithEnvelope(
                        Base64.getEncoder().encodeToString(body), null, headers, "base64"));
    }

    private static boolean isJson(MediaType type) {
        return MediaType.APPLICATION_JSON.isCompatibleWith(type) || type.getSubtype().endsWith("+json");
    }

    /**
     * An object or array is kept as the bytes the function sent: the control plane only forwards
     * a result, so building objects for it and serializing them again was pure overhead, and what
     * it retains is then the text rather than a tree several times its size. A scalar is small
     * whatever it is, and stays the plain value it always was.
     */
    private static Object decodeJson(byte[] body, boolean blankIsEmpty) {
        int first = 0;
        while (first < body.length && isJsonWhitespace(body[first])) {
            first++;
        }
        if (first == body.length && blankIsEmpty) {
            return null;
        }
        if (first < body.length && (body[first] == '{' || body[first] == '[')) {
            return RawJsonReader.read(body);
        }
        return JSON_FALLBACK_MAPPER.readValue(body, Object.class);
    }

    private static boolean isJsonWhitespace(byte b) {
        return b == ' ' || b == '\n' || b == '\r' || b == '\t';
    }

    private static Map<String, String> extractAllowedHeaders(HttpHeaders headers) {
        Map<String, String> raw = new LinkedHashMap<>();
        headers.forEach((name, values) -> {
            if (!values.isEmpty()) {
                raw.put(name, values.get(0));
            }
        });
        return ResponseHeaderPolicy.filterAllowedHeaders(raw);
    }
}
