package nanofaas

import (
	"context"
	"net/http"
	"strings"
	"testing"
)

func TestInvokeSaturationPreservesReservations(t *testing.T) {
	rt := newLimitedTestRuntime(RuntimeSettings{MaxConcurrentHandlers: 1})
	rt.Register("never", func(context.Context, InvocationRequest) (any, error) {
		t.Error("rejected invocation started handler")
		return nil, nil
	})
	handler := occupyHandler(t, rt, true)
	defer handler.release()
	before := rt.limits.snapshot()
	response := invokeRequest(rt, strings.NewReader(`{"input":null}`))
	assertRuntimeError(t, response, http.StatusTooManyRequests,
		"RUNTIME_HANDLER_SATURATED", "Runtime handler capacity exhausted")
	if response.Header().Get("Retry-After") != "1" {
		t.Fatal("missing retry hint")
	}
	if got := rt.limits.snapshot(); got != before {
		t.Fatalf("handler accounting changed: %+v -> %+v", before, got)
	}
	handler.release()
	assertNoRuntimeLeaks(t, rt)
}

func occupyHandler(t *testing.T, rt *Runtime, full bool) *handlerReservation {
	t.Helper()
	if !full {
		return nil
	}
	handler := rt.limits.tryReserveHandler()
	if handler == nil {
		t.Fatal("fixture handler reservation failed")
	}
	handler.retainInput(128)
	return handler
}

func assertNoRuntimeLeaks(t *testing.T, rt *Runtime) {
	t.Helper()
	if got := rt.limits.snapshot(); got.activeHandlers != 0 || got.inputBytes != 0 || got.outputBytes != 0 {
		t.Fatalf("handler leak: %+v", got)
	}
}
