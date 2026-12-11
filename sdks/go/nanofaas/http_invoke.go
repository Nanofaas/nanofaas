package nanofaas

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"time"
)

const contentTypeHeader = "Content-Type"

func (r *Runtime) handleInvoke(w http.ResponseWriter, req *http.Request) {
	if r.rejectBeforeAdmission(w, req) {
		return
	}
	handler, err := r.ResolveHandler()
	if err != nil {
		writeErrorJSON(w, http.StatusInternalServerError, "Handler not configured")
		return
	}
	handlerReservation := r.limits.tryReserveHandler()
	if handlerReservation == nil {
		r.writeHandlerUnavailable(w)
		return
	}

	request, inputBytes, readErr := r.readInvocationRequest(req)
	if readErr != nil {
		handlerReservation.release()
		writeReadError(w, readErr)
		return
	}
	runtimeContext := r.settings.ResolveInvocationContext(req.Header.Get("X-Execution-Id"), req.Header.Get("X-Trace-Id"))
	if runtimeContext.ExecutionID == "" {
		handlerReservation.release()
		writeErrorJSON(w, http.StatusBadRequest, "Execution ID not configured")
		return
	}
	handlerReservation.retainInput(inputBytes)

	isColdStart := r.coldStart.FirstInvocation()
	if isColdStart {
		r.markColdStart()
	}
	r.coldStart.MarkFirstRequestArrival()
	ctx := WithInvocationContext(req.Context(), runtimeContext.ExecutionID, runtimeContext.TraceID)
	ctx, cancel := context.WithTimeout(ctx, r.settings.HandlerTimeout)
	defer cancel()

	resultCh := make(chan handlerOutcome)
	start := time.Now()
	go runHandler(ctx, handler, request, handlerReservation, resultCh)
	// Only the handler goroutine keeps the input; it drops it once the handler returns.
	request = InvocationRequest{}

	select {
	case result := <-resultCh:
		r.markHandlerDuration(time.Since(start).Seconds())
		r.handleInvokeResult(w, result.output, result.err, isColdStart, runtimeContext)
	case <-ctx.Done():
		r.markHandlerDuration(time.Since(start).Seconds())
		r.handleInvokeTimeout(w, ctx)
	}
}

type handlerOutcome struct {
	output any
	err    error
}

// runHandler runs one invocation, turning a panic into an error, and returns its handler
// permit when the handler really ends; the result is dropped if the caller stopped waiting.
func runHandler(ctx context.Context, handler Handler, request InvocationRequest,
	reservation *handlerReservation, resultCh chan<- handlerOutcome) {
	defer reservation.release()
	result := callHandler(ctx, handler, request)
	request = InvocationRequest{} // release the input before waiting for the caller
	select {
	case resultCh <- result:
	case <-ctx.Done():
	}
}

func callHandler(ctx context.Context, handler Handler, request InvocationRequest) (result handlerOutcome) {
	defer func() {
		if recovered := recover(); recovered != nil {
			result.err = fmt.Errorf("handler panic: %v", recovered)
		}
	}()
	result.output, result.err = handler(ctx, request)
	return result
}

func (r *Runtime) rejectBeforeAdmission(w http.ResponseWriter, req *http.Request) bool {
	if req.Method != http.MethodPost {
		w.WriteHeader(http.StatusMethodNotAllowed)
		return true
	}
	if !r.limits.snapshot().accepting {
		writeStopping(w)
		return true
	}
	return false
}

func (r *Runtime) writeHandlerUnavailable(w http.ResponseWriter) {
	if !r.limits.snapshot().accepting {
		writeStopping(w)
		return
	}
	writeRetryableRuntimeError(w, http.StatusTooManyRequests,
		"RUNTIME_HANDLER_SATURATED", "Runtime handler capacity exhausted")
}

func writeReadError(w http.ResponseWriter, readErr error) {
	switch {
	case errors.Is(readErr, errPayloadTooLarge):
		writeRuntimeError(w, http.StatusRequestEntityTooLarge,
			"RUNTIME_INPUT_TOO_LARGE", "Runtime input exceeds configured byte limit")
	case errors.Is(readErr, context.DeadlineExceeded):
		writeRuntimeError(w, http.StatusRequestTimeout,
			"RUNTIME_BODY_READ_TIMEOUT", "Runtime request body read timed out")
	case errors.Is(readErr, context.Canceled):
		// The client is gone: there is nobody to answer.
	case errors.Is(readErr, errInvalidJSON):
		writeRuntimeError(w, http.StatusBadRequest, "INVALID_JSON", "Invocation body is not a JSON invocation envelope")
	default:
		writeErrorJSON(w, http.StatusBadRequest, "Malformed request body")
	}
}

func writeStopping(w http.ResponseWriter) {
	writeRetryableRuntimeError(w, http.StatusServiceUnavailable, "RUNTIME_STOPPING", "Runtime is stopping")
}

func (r *Runtime) readInvocationRequest(req *http.Request) (InvocationRequest, int64, error) {
	if req.ContentLength > r.settings.MaxInputBytes {
		return InvocationRequest{}, 0, errPayloadTooLarge
	}
	ctx, cancel := context.WithTimeout(req.Context(), r.settings.BodyReadTimeout)
	defer cancel()
	stopClose := context.AfterFunc(ctx, func() { _ = req.Body.Close() })
	defer stopClose()
	body, err := io.ReadAll(io.LimitReader(req.Body, r.settings.MaxInputBytes+1))
	if ctx.Err() != nil {
		return InvocationRequest{}, 0, ctx.Err()
	}
	if err != nil {
		return InvocationRequest{}, 0, err
	}
	if int64(len(body)) > r.settings.MaxInputBytes {
		return InvocationRequest{}, 0, errPayloadTooLarge
	}
	var request InvocationRequest
	// Unmarshal leaves a struct untouched on JSON null: only an object is an envelope.
	if trimmed := bytes.TrimSpace(body); len(trimmed) == 0 || trimmed[0] != '{' {
		return InvocationRequest{}, 0, errInvalidJSON
	}
	if err := json.Unmarshal(body, &request); err != nil {
		return InvocationRequest{}, 0, fmt.Errorf("%w: %w", errInvalidJSON, err)
	}
	return request, int64(len(body)), nil
}

// handleInvokeResult answers with the handler's result; the HTTP response is the only completion.
func (r *Runtime) handleInvokeResult(w http.ResponseWriter, output any, handlerErr error, isColdStart bool,
	runtimeContext InvocationContext) {
	logger := Logger(WithInvocationContext(context.Background(), runtimeContext.ExecutionID, runtimeContext.TraceID), r.logger)
	if handlerErr != nil {
		r.markInvocation("error")
		logger.Error("handler failed", "exception", handlerErr.Error())
		writeRuntimeError(w, http.StatusInternalServerError, "HANDLER_ERROR", "Handler failed")
		return
	}

	envelope, isEnvelope := output.(HandlerResponse)
	if isEnvelope && !IsStatusCodeValid(envelope.StatusCode) {
		message := fmt.Sprintf("Handler returned invalid statusCode: %d", envelope.StatusCode)
		logger.Warn("Handler returned invalid statusCode, treating as platform error", "statusCode", envelope.StatusCode)
		r.markInvocation("error")
		writeRuntimeError(w, http.StatusInternalServerError, "OUTPUT_SERIALIZATION_ERROR", message)
		return
	}

	outputForWire, status := output, http.StatusOK
	if isEnvelope {
		outputForWire, status = envelope.Output, envelope.StatusCode
	}
	body, err := encodeJSONBounded(outputForWire, r.settings.MaxOutputBytes)
	if err != nil {
		r.markInvocation("error")
		if errors.Is(err, errPayloadTooLarge) {
			writeRuntimeError(w, http.StatusInternalServerError,
				"RUNTIME_OUTPUT_TOO_LARGE", "Runtime output exceeds configured byte limit")
		} else {
			writeRuntimeError(w, http.StatusInternalServerError,
				"OUTPUT_SERIALIZATION_ERROR", "Handler output could not be serialized")
		}
		return
	}

	// Envelope headers become visible only once the output has been encoded.
	if isEnvelope {
		for key, value := range FilterAllowedHeaders(envelope.Headers) {
			w.Header().Set(key, value)
		}
		w.Header().Set("X-NanoFaaS-Function-Status", "true")
		if envelope.Encoding != "" {
			w.Header().Set("X-NanoFaaS-Encoding", envelope.Encoding)
		}
	}
	r.markInvocation("success")
	r.setSuccessHeaders(w, isColdStart)
	w.WriteHeader(status)
	releaseOutput := r.limits.retainOutput(int64(len(body)))
	defer releaseOutput()
	_, _ = w.Write(body)
}

func (r *Runtime) setSuccessHeaders(w http.ResponseWriter, isColdStart bool) {
	if isColdStart {
		w.Header().Set("X-Cold-Start", "true")
		w.Header().Set("X-Init-Duration-Ms", formatInitDurationHeader(r.coldStart.InitDurationMs()))
	}
	if w.Header().Get(contentTypeHeader) == "" {
		w.Header().Set(contentTypeHeader, "application/json")
	}
}

// handleInvokeTimeout answers a handler deadline; a cancelled request has nobody left to answer.
func (r *Runtime) handleInvokeTimeout(w http.ResponseWriter, ctx context.Context) {
	if errors.Is(ctx.Err(), context.DeadlineExceeded) {
		r.markInvocation("timeout")
		writeRuntimeError(w, http.StatusGatewayTimeout, "HANDLER_TIMEOUT", "Handler exceeded configured timeout")
		return
	}
	r.markInvocation("error")
}

func writeErrorJSON(w http.ResponseWriter, status int, message string) {
	writeJSON(w, status, map[string]string{"error": message})
}

func writeRuntimeError(w http.ResponseWriter, status int, code, message string) {
	writeJSON(w, status, map[string]any{"error": ErrorInfo{Code: code, Message: message}})
}

func writeRetryableRuntimeError(w http.ResponseWriter, status int, code, message string) {
	w.Header().Set("Retry-After", "1")
	writeRuntimeError(w, status, code, message)
}

func writeJSON(w http.ResponseWriter, status int, body any) {
	w.Header().Set(contentTypeHeader, "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(body)
}
