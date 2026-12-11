package nanofaas

import (
	"context"
	"strings"
	"testing"
)

func TestEnvelopeRuntimeFailuresDoNotPublishFunctionHeaders(t *testing.T) {
	cases := []struct {
		name     string
		output   any
		settings RuntimeSettings
		status   int
		code     string
		message  string
	}{
		{"oversized-output", strings.Repeat("x", 512), RuntimeSettings{MaxOutputBytes: 128},
			500, "RUNTIME_OUTPUT_TOO_LARGE", "Runtime output exceeds configured byte limit"},
		{"unserializable-output", func() {}, RuntimeSettings{},
			500, "OUTPUT_SERIALIZATION_ERROR", "Handler output could not be serialized"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			rt := NewRuntime(WithSettings(tc.settings))
			rt.Register("envelope", func(context.Context, InvocationRequest) (any, error) {
				return HandlerResponse{Output: tc.output, StatusCode: 201,
					Headers:  map[string]string{"Location": "/created", "ETag": "function", "Content-Type": "application/octet-stream"},
					Encoding: "base64"}, nil
			})
			response := invokeRequest(rt, strings.NewReader(`{"input":null}`))
			assertRuntimeError(t, response, tc.status, tc.code, tc.message)
			for _, key := range []string{"X-NanoFaaS-Function-Status", "X-NanoFaaS-Encoding", "Location", "ETag"} {
				if value := response.Header().Get(key); value != "" {
					t.Errorf("runtime failure leaked function header %s=%q", key, value)
				}
			}
			if response.Header().Get("Content-Type") != "application/json" {
				t.Errorf("runtime failure content type = %q", response.Header().Get("Content-Type"))
			}
			assertNoRuntimeLeaks(t, rt)
		})
	}
}
