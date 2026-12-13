package it.unimib.datai.nanofaas.controlplane.api;

import it.unimib.datai.nanofaas.controlplane.input.InvocationInputRejectedException;
import it.unimib.datai.nanofaas.controlplane.registry.FunctionApplicationPendingException;
import it.unimib.datai.nanofaas.controlplane.registry.FunctionRemovalPendingException;
import it.unimib.datai.nanofaas.deploymentproviderapi.ImageValidationException;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.bind.support.WebExchangeBindException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebInputException;

import java.util.List;
import java.util.Map;

/**
 * Global exception handler for consistent error responses across all controllers.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /**
     * Handles validation errors from @Valid request bodies (servlet and reactive binding).
     */
    @ExceptionHandler({MethodArgumentNotValidException.class, WebExchangeBindException.class})
    public ResponseEntity<Map<String, Object>> handleBindingErrors(Exception ex) {
        var bindingResult = ex instanceof MethodArgumentNotValidException manve
                ? manve.getBindingResult()
                : ((WebExchangeBindException) ex).getBindingResult();
        List<String> errors = bindingResult
                .getFieldErrors()
                .stream()
                .map(error -> error.getField() + ": " + error.getDefaultMessage())
                .toList();

        log.debug("Validation failed: {}", errors);
        return ResponseEntity.badRequest().body(ApiErrorResponses.validationBody(errors));
    }

    /**
     * Handles constraint violations from @Validated annotations on path/query params.
     */
    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<Map<String, Object>> handleConstraintViolation(
            ConstraintViolationException ex) {
        List<String> errors = ex.getConstraintViolations()
                .stream()
                .map(v -> {
                    String path = v.getPropertyPath().toString();
                    // Extract just the parameter name from paths like "invokeSync.name"
                    int lastDot = path.lastIndexOf('.');
                    String paramName = lastDot >= 0 ? path.substring(lastDot + 1) : path;
                    return paramName + ": " + v.getMessage();
                })
                .toList();

        log.debug("Constraint violation: {}", errors);
        return ResponseEntity.badRequest().body(ApiErrorResponses.validationBody(errors));
    }

    @ExceptionHandler(ServerWebInputException.class)
    public ResponseEntity<Map<String, Object>> handleServerWebInputException(
            ServerWebInputException ex) {
        log.debug("Bad request: {}", ex.getMessage());
        return ResponseEntity.badRequest().body(ApiErrorResponses.body(
                "BAD_REQUEST",
                ex.getReason() != null ? ex.getReason() : "Invalid request"
        ));
    }

    /**
     * Spring's own errors (an unknown path, a wrong method or media type) reach the API here. The
     * code is the status's name, as {@code BAD_REQUEST} is above, not {@code HttpStatus.toString()}'s
     * "404 NOT_FOUND"; a status Spring has no name for becomes {@code HTTP_<code>}.
     */
    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, Object>> handleResponseStatusException(
            ResponseStatusException ex) {
        HttpStatusCode status = ex.getStatusCode();
        log.debug("Response status exception: {} {}", status, ex.getReason());
        // Keep the exception's headers: Allow on a 405 (RFC 9110 §15.5.6), Accept on a 415.
        return ResponseEntity.status(status).headers(ex.getHeaders()).body(ApiErrorResponses.body(
                status instanceof HttpStatus named ? named.name() : "HTTP_" + status.value(),
                ex.getReason() != null ? ex.getReason() : "Request error"
        ));
    }

    /**
     * {@link InvocationInputRejectedException} lives in the mandatory {@code :execution-runtime}
     * library, which must not depend on Spring Web, so it cannot extend
     * {@code ServerWebInputException} (caught by {@link #handleServerWebInputException} above).
     * This handler gives it the same HTTP 400 mapping: same status, same {@code BAD_REQUEST}
     * error code, same message.
     */
    @ExceptionHandler(InvocationInputRejectedException.class)
    public ResponseEntity<Map<String, Object>> handleInvocationInputRejected(
            InvocationInputRejectedException ex) {
        log.debug("Bad request: {}", ex.getMessage());
        return ResponseEntity.badRequest().body(ApiErrorResponses.body("BAD_REQUEST", ex.getMessage()));
    }

    @ExceptionHandler(ImageValidationException.class)
    public ResponseEntity<Map<String, Object>> handleImageValidationException(
            ImageValidationException ex) {
        log.debug("Image validation failed: {} {}", ex.errorCode(), ex.getMessage());
        return ResponseEntity.status(ex.status()).body(ApiErrorResponses.body(ex.errorCode(), ex.getMessage()));
    }

    /**
     * A partially deprovisioned function: its backend still owns resources it could not delete, so
     * the function admits no invocation and accepts no change until a retried delete finishes the
     * cleanup. The body names what is left, because that is what the operator has to act on.
     */
    @ExceptionHandler(FunctionRemovalPendingException.class)
    public ResponseEntity<Map<String, Object>> handleFunctionRemovalPending(
            FunctionRemovalPendingException ex) {
        log.warn("Function '{}' is in pending removal: {}", ex.functionName(), ex.remainingResources());
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(ApiErrorResponses.body(FunctionRemovalPendingException.ERROR_CODE, ex.getMessage()));
    }

    @ExceptionHandler(FunctionApplicationPendingException.class)
    public ResponseEntity<Map<String, Object>> handleFunctionApplicationPending(
            FunctionApplicationPendingException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(ApiErrorResponses.body(FunctionApplicationPendingException.ERROR_CODE, ex.getMessage()));
    }

    /**
     * Handles unexpected exceptions with a generic error response.
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleGenericException(Exception ex) {
        log.error("Unexpected error: {}", ex.getMessage(), ex);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(ApiErrorResponses.body("INTERNAL_ERROR", "An unexpected error occurred"));
    }

}
