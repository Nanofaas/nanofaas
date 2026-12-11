package nanofaas

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func TestInvokeRejectsInputOverLimitBeforeHandler(t *testing.T) {
	var called atomic.Bool
	rt := newLimitedTestRuntime(RuntimeSettings{MaxInputBytes: 16})
	rt.Register("never", func(context.Context, InvocationRequest) (any, error) {
		called.Store(true)
		return "unexpected", nil
	})

	rec := invokeRequest(rt, strings.NewReader(`{"input":"0123456789"}`))

	assertRuntimeError(t, rec, http.StatusRequestEntityTooLarge,
		"RUNTIME_INPUT_TOO_LARGE", "Runtime input exceeds configured byte limit")
	if called.Load() {
		t.Fatal("oversized input reached handler")
	}
}

func TestInvokeRejectsOutputOverLimitWithCanonicalError(t *testing.T) {
	rt := newLimitedTestRuntime(RuntimeSettings{MaxOutputBytes: 8})
	rt.Register("large", func(context.Context, InvocationRequest) (any, error) {
		return "0123456789", nil
	})

	rec := invokeRequest(rt, strings.NewReader(`{"input":null}`))

	assertRuntimeError(t, rec, http.StatusInternalServerError,
		"RUNTIME_OUTPUT_TOO_LARGE", "Runtime output exceeds configured byte limit")
}

func TestInvokeReportsUnsupportedJSONAsSerializationError(t *testing.T) {
	rt := newLimitedTestRuntime(RuntimeSettings{})
	rt.Register("unsupported", func(context.Context, InvocationRequest) (any, error) {
		return func() {}, nil
	})

	rec := invokeRequest(rt, strings.NewReader(`{"input":null}`))

	assertRuntimeError(t, rec, http.StatusInternalServerError,
		"OUTPUT_SERIALIZATION_ERROR", "Handler output could not be serialized")
}

func TestInvokeHandlerFailureUsesCanonicalPlatformError(t *testing.T) {
	rt := newLimitedTestRuntime(RuntimeSettings{})
	rt.Register("failure", func(context.Context, InvocationRequest) (any, error) {
		return nil, io.ErrUnexpectedEOF
	})

	rec := invokeRequest(rt, strings.NewReader(`{"input":null}`))

	assertRuntimeError(t, rec, http.StatusInternalServerError, "HANDLER_ERROR", "Handler failed")
}

func TestInvokeKeepsHandlerSaturatedUntilTimedOutWorkPhysicallyStops(t *testing.T) {
	block := make(chan struct{})
	started := make(chan struct{})
	rt := newLimitedTestRuntime(RuntimeSettings{MaxConcurrentHandlers: 1, HandlerTimeout: 20 * time.Millisecond})
	rt.Register("blocking", func(context.Context, InvocationRequest) (any, error) {
		select {
		case <-started:
		default:
			close(started)
		}
		<-block
		return "done", nil
	})

	firstDone := make(chan *httptest.ResponseRecorder, 1)
	go func() { firstDone <- invokeRequest(rt, strings.NewReader(`{"input":null}`)) }()
	<-started
	first := <-firstDone
	assertRuntimeError(t, first, http.StatusGatewayTimeout, "HANDLER_TIMEOUT", "Handler exceeded configured timeout")

	second := invokeRequest(rt, strings.NewReader(`{"input":null}`))
	assertRuntimeError(t, second, http.StatusTooManyRequests,
		"RUNTIME_HANDLER_SATURATED", "Runtime handler capacity exhausted")
	if second.Header().Get("Retry-After") != "1" {
		t.Fatal("handler saturation must be retryable")
	}

	close(block)
	deadline := time.After(time.Second)
	for rt.limits.snapshot().activeHandlers != 0 {
		select {
		case <-deadline:
			t.Fatal("physical handler permit did not drain")
		case <-rt.limits.changedSignal():
		}
	}
}

func TestInvokeRejectsWhileRuntimeStopping(t *testing.T) {
	rt := newLimitedTestRuntime(RuntimeSettings{})
	rt.Register("never", func(context.Context, InvocationRequest) (any, error) { return "unexpected", nil })
	rt.limits.stopAdmission()

	rec := invokeRequest(rt, strings.NewReader(`{"input":null}`))

	assertRuntimeError(t, rec, http.StatusServiceUnavailable, "RUNTIME_STOPPING", "Runtime is stopping")
	if rec.Header().Get("Retry-After") != "1" {
		t.Fatal("stopping response must be retryable")
	}
}

func TestHealthRemainsAvailableWhileInvokeCapacityIsSaturated(t *testing.T) {
	rt := newLimitedTestRuntime(RuntimeSettings{MaxConcurrentHandlers: 1})
	handlerReservation := rt.limits.tryReserveHandler()
	if handlerReservation == nil {
		t.Fatal("failed to saturate invoke capacity")
	}
	defer handlerReservation.release()
	req := httptest.NewRequest(http.MethodGet, "/health", nil)
	rec := httptest.NewRecorder()

	rt.Handler().ServeHTTP(rec, req)

	if rec.Code != http.StatusOK || strings.TrimSpace(rec.Body.String()) != `{"status":"ok"}` {
		t.Fatalf("health failed under saturation: %d %s", rec.Code, rec.Body.String())
	}
}

type blockingBody struct {
	closed chan struct{}
}

func (b *blockingBody) Read([]byte) (int, error) {
	<-b.closed
	return 0, io.ErrClosedPipe
}

func (b *blockingBody) Close() error {
	select {
	case <-b.closed:
	default:
		close(b.closed)
	}
	return nil
}

func TestInvokeBodyReadHasFiniteRuntimeDeadline(t *testing.T) {
	rt := newLimitedTestRuntime(RuntimeSettings{BodyReadTimeout: 20 * time.Millisecond})
	rt.Register("never", func(context.Context, InvocationRequest) (any, error) { return nil, nil })
	body := &blockingBody{closed: make(chan struct{})}

	start := time.Now()
	rec := invokeRequest(rt, body)

	assertRuntimeError(t, rec, http.StatusRequestTimeout,
		"RUNTIME_BODY_READ_TIMEOUT", "Runtime request body read timed out")
	if elapsed := time.Since(start); elapsed > 500*time.Millisecond {
		t.Fatalf("body read deadline was not finite: %s", elapsed)
	}
}

func TestInvokeTracksInputUntilPhysicalHandlerCompletion(t *testing.T) {
	started := make(chan struct{})
	release := make(chan struct{})
	rt := newLimitedTestRuntime(RuntimeSettings{})
	rt.Register("blocking", func(context.Context, InvocationRequest) (any, error) {
		close(started)
		<-release
		return "ok", nil
	})
	done := make(chan struct{})
	go func() {
		invokeRequest(rt, strings.NewReader(`{"input":"retained"}`))
		close(done)
	}()
	<-started
	if got := rt.limits.snapshot().inputBytes; got == 0 {
		t.Fatal("active handler input bytes were not tracked")
	}
	close(release)
	<-done
	// The response can finish before the handler goroutine runs its deferred
	// release. Observe physical completion before asserting drained accounting.
	drainCtx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()
	if err := rt.limits.waitForHandlers(drainCtx); err != nil {
		t.Fatalf("physical handler did not drain: %v", err)
	}
	if got := rt.limits.snapshot().inputBytes; got != 0 {
		t.Fatalf("input bytes did not drain: %d", got)
	}
}

type blockingResponseWriter struct {
	header  http.Header
	started chan struct{}
	release chan struct{}
}

func (w *blockingResponseWriter) Header() http.Header { return w.header }
func (w *blockingResponseWriter) WriteHeader(int)     {}
func (w *blockingResponseWriter) Write(body []byte) (int, error) {
	close(w.started)
	<-w.release
	return len(body), nil
}

func TestInvokeTracksOutputUntilResponseWriteCompletes(t *testing.T) {
	rt := newLimitedTestRuntime(RuntimeSettings{})
	rt.Register("output", func(context.Context, InvocationRequest) (any, error) { return "retained", nil })
	req := httptest.NewRequest(http.MethodPost, "/invoke", strings.NewReader(`{"input":null}`))
	req.Header.Set("X-Execution-Id", "exec-1")
	w := &blockingResponseWriter{header: make(http.Header), started: make(chan struct{}), release: make(chan struct{})}
	done := make(chan struct{})
	go func() {
		rt.Handler().ServeHTTP(w, req)
		close(done)
	}()
	<-w.started
	if got := rt.limits.snapshot().outputBytes; got == 0 {
		t.Fatal("serialized output bytes were not tracked while retained")
	}
	close(w.release)
	<-done
	if got := rt.limits.snapshot().outputBytes; got != 0 {
		t.Fatalf("output bytes did not drain: %d", got)
	}
}

func TestInvokeCancellationRequestsHandlerStopWithoutResponse(t *testing.T) {
	rt := newLimitedTestRuntime(RuntimeSettings{})
	started := make(chan struct{})
	rt.Register("cancel", func(ctx context.Context, _ InvocationRequest) (any, error) {
		close(started)
		<-ctx.Done()
		return nil, ctx.Err()
	})
	ctx, cancel := context.WithCancel(context.Background())
	req := httptest.NewRequest(http.MethodPost, "/invoke", strings.NewReader(`{"input":null}`)).WithContext(ctx)
	req.Header.Set("X-Execution-Id", "exec-cancel")
	req.Header.Set("X-Dispatch-Attempt", "2")
	rec := httptest.NewRecorder()
	done := make(chan struct{})
	go func() {
		rt.Handler().ServeHTTP(rec, req)
		close(done)
	}()
	<-started
	cancel()
	<-done
	if rec.Body.Len() != 0 {
		t.Fatalf("cancelled client received a response body: %s", rec.Body.String())
	}
	drainCtx, drainCancel := context.WithTimeout(context.Background(), time.Second)
	defer drainCancel()
	if err := rt.limits.waitForHandlers(drainCtx); err != nil {
		t.Fatalf("cancelled handler did not physically drain: %v", err)
	}
}

func newLimitedTestRuntime(overrides RuntimeSettings) *Runtime {
	settings := RuntimeSettings{
		ExecutionID:           "exec-1",
		HandlerTimeout:        time.Second,
		MaxConcurrentHandlers: 2,
		MaxInputBytes:         1024,
		MaxOutputBytes:        1024,
		BodyReadTimeout:       time.Second,
		ShutdownTimeout:       time.Second,
	}
	mergeRuntimeSettings(&settings, overrides)
	return NewRuntime(WithSettings(settings))
}

func invokeRequest(rt *Runtime, body io.Reader) *httptest.ResponseRecorder {
	req := httptest.NewRequest(http.MethodPost, "/invoke", body)
	req.Header.Set("X-Execution-Id", "exec-1")
	rec := httptest.NewRecorder()
	rt.Handler().ServeHTTP(rec, req)
	return rec
}

func assertRuntimeError(t *testing.T, rec *httptest.ResponseRecorder, status int, code, message string) {
	t.Helper()
	if rec.Code != status {
		t.Fatalf("unexpected status %d body=%s", rec.Code, rec.Body.String())
	}
	var body struct {
		Error ErrorInfo `json:"error"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &body); err != nil {
		t.Fatalf("invalid error JSON: %v body=%q", err, rec.Body.String())
	}
	if body.Error.Code != code || body.Error.Message != message {
		t.Fatalf("unexpected error: %+v", body.Error)
	}
}
