package nanofaas

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

type failureCorpus struct {
	CallbackSources    []string
	SuccessOutput      map[string]any
	InvocationEnvelope struct {
		Valid                 json.RawMessage
		MalformedBodies       []string `json:"malformedBodies"`
		MalformedExecutionIDs []string `json:"malformedExecutionIds"`
	}
	Config struct {
		DeadlineMS, BodyReadTimeoutMS, HandlerTimeoutMS, MaxOutputBytes, DispatchAttempt int
		ExecutionID, TraceID, LegacyCallbackPath                                         string
	}
	ContractDefinitions map[string]struct {
		HTTPStatus       int
		ErrorCode        *string
		HandlerStarted   bool
		CallbackRequests int
	}
}

func loadFailureCorpus(t *testing.T) failureCorpus {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	output, err := exec.CommandContext(ctx, "python3", "../../runtime-contract/validate_saturation_wire_corpus.py",
		"../../runtime-contract/failure-wire-corpus.json").CombinedOutput()
	if err != nil {
		t.Fatalf("shared failure validator: %v\n%s", err, output)
	}
	data, err := os.ReadFile("../../runtime-contract/failure-wire-corpus.json")
	if err != nil {
		t.Fatal(err)
	}
	var corpus failureCorpus
	if err := json.Unmarshal(data, &corpus); err != nil {
		t.Fatal(err)
	}
	return corpus
}

// TestSharedFailureWireCorpus drives a runtime configured from the environment, as in a pod:
// every warm result travels only in the /invoke response, whatever callback URL is configured.
func TestSharedFailureWireCorpus(t *testing.T) {
	corpus := loadFailureCorpus(t)
	for _, source := range corpus.CallbackSources {
		t.Run(source, func(t *testing.T) {
			var callbacks atomic.Int32
			receiver := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				callbacks.Add(1)
				_, _ = io.Copy(io.Discard, r.Body)
				w.WriteHeader(http.StatusNoContent)
			}))
			defer receiver.Close()
			callbackURL := receiver.URL + strings.TrimSuffix(corpus.Config.LegacyCallbackPath, "/seed:complete")
			t.Setenv("EXECUTION_ID", "")
			t.Setenv("CALLBACK_URL", "")
			if source == "env" || source == "both" {
				t.Setenv("CALLBACK_URL", callbackURL)
			}
			t.Setenv("NANOFAAS_HANDLER_TIMEOUT", strconv.Itoa(corpus.Config.HandlerTimeoutMS))
			t.Setenv("NANOFAAS_BODY_READ_TIMEOUT", strconv.Itoa(corpus.Config.BodyReadTimeoutMS))
			t.Setenv("NANOFAAS_MAX_OUTPUT_BYTES", strconv.Itoa(corpus.Config.MaxOutputBytes))
			rt := NewRuntime()
			var mu sync.Mutex
			behaviour := "success"
			var starts atomic.Int32
			rt.Register("failure", func(ctx context.Context, _ InvocationRequest) (any, error) {
				starts.Add(1)
				mu.Lock()
				current := behaviour
				mu.Unlock()
				switch current {
				case "handler-error":
					return nil, errors.New("contract failure")
				case "handler-timeout":
					<-ctx.Done()
					return nil, ctx.Err()
				case "output-too-large":
					return strings.Repeat("x", corpus.Config.MaxOutputBytes+1), nil
				case "envelope-serialization-failure":
					return HandlerResponse{Output: func() {}, StatusCode: 201}, nil
				}
				return corpus.SuccessOutput, nil
			})
			invoke := func(t *testing.T, name string, withID bool, malformed string) {
				t.Helper()
				expected := corpus.ContractDefinitions[name]
				mu.Lock()
				behaviour = name
				mu.Unlock()
				before := starts.Load()
				var body io.Reader = strings.NewReader(string(corpus.InvocationEnvelope.Valid))
				if name == "ingress-io-timeout" {
					body = &blockingBody{closed: make(chan struct{})}
				} else if name == "malformed-invocation-json" {
					body = strings.NewReader(malformed)
				}
				req := httptest.NewRequest("POST", "/invoke", body)
				if withID {
					req.Header.Set("X-Execution-Id", corpus.Config.ExecutionID)
				}
				req.Header.Set("X-Trace-Id", corpus.Config.TraceID)
				req.Header.Set("X-Dispatch-Attempt", strconv.Itoa(corpus.Config.DispatchAttempt))
				if source == "header" || source == "both" {
					req.Header.Set("X-Callback-Url", callbackURL)
				}
				rec := httptest.NewRecorder()
				rt.Handler().ServeHTTP(rec, req)
				started := starts.Load() != before
				if rec.Code != expected.HTTPStatus || started != expected.HandlerStarted {
					t.Fatalf("%s %q: status=%d started=%v body=%s", name, malformed, rec.Code, started, rec.Body.String())
				}
				var response map[string]any
				if err := json.Unmarshal(rec.Body.Bytes(), &response); err != nil {
					t.Fatalf("%s: %v body=%s", name, err, rec.Body.String())
				}
				if expected.ErrorCode == nil {
					if response["result"] != corpus.SuccessOutput["result"] {
						t.Fatalf("%s: body=%v", name, response)
					}
					return
				}
				e, _ := response["error"].(map[string]any)
				if e == nil || e["code"] != *expected.ErrorCode || e["message"] == "" || e["message"] == nil {
					t.Fatalf("%s %q: error=%v", name, malformed, response)
				}
			}
			for name := range corpus.ContractDefinitions {
				t.Run(name, func(t *testing.T) {
					type attempt struct {
						withID    bool
						malformed string
					}
					attempts := []attempt{{withID: true}}
					if name == "malformed-invocation-json" {
						attempts = nil
						for _, body := range corpus.InvocationEnvelope.MalformedBodies {
							for _, id := range corpus.InvocationEnvelope.MalformedExecutionIDs {
								attempts = append(attempts, attempt{id == "present", body})
							}
						}
					}
					for _, a := range attempts {
						invoke(t, name, a.withID, a.malformed)
						invoke(t, "success", true, "")
					}
				})
			}
			deadline := time.Now().Add(time.Duration(corpus.Config.DeadlineMS) * time.Millisecond)
			for snap := rt.limits.snapshot(); snap.activeHandlers != 0 || snap.inputBytes != 0 || snap.outputBytes != 0; snap = rt.limits.snapshot() {
				if time.Now().After(deadline) {
					t.Fatalf("retained resources=%+v", snap)
				}
				time.Sleep(5 * time.Millisecond)
			}
			time.Sleep(100 * time.Millisecond)
			if n := callbacks.Load(); n != 0 {
				t.Fatalf("warm invocations sent %d callbacks", n)
			}
		})
	}
}
