package nanofaas

import (
	"os"
	"strconv"
	"strings"
	"time"
)

const (
	defaultHandlerTimeout              = 30 * time.Second
	defaultMaxConcurrentHandlers       = 32
	defaultMaxInputBytes         int64 = 1024 * 1024
	defaultMaxOutputBytes        int64 = 1024 * 1024
	defaultBodyReadTimeout             = 5 * time.Second
	defaultShutdownTimeout             = 5 * time.Second
	maximumHandlerTimeout              = time.Hour
	maximumConcurrentHandlers          = 4096
	maximumInputBytes            int64 = 64 * 1024 * 1024
	maximumOutputBytes           int64 = 64 * 1024 * 1024
	maximumBodyReadTimeout             = 5 * time.Minute
	maximumShutdownTimeout             = 5 * time.Minute
)

type RuntimeSettings struct {
	Port                  string
	ExecutionID           string
	TraceID               string
	FunctionHandler       string
	HandlerTimeout        time.Duration
	MaxConcurrentHandlers int
	MaxInputBytes         int64
	MaxOutputBytes        int64
	BodyReadTimeout       time.Duration
	ShutdownTimeout       time.Duration
}

type InvocationContext struct {
	ExecutionID string
	TraceID     string
}

func LoadRuntimeSettingsFromEnv() RuntimeSettings {
	port := os.Getenv("PORT")
	if port == "" {
		port = "8080"
	}

	return RuntimeSettings{
		Port:                  port,
		ExecutionID:           os.Getenv("EXECUTION_ID"),
		TraceID:               os.Getenv("TRACE_ID"),
		FunctionHandler:       os.Getenv("FUNCTION_HANDLER"),
		HandlerTimeout:        durationSetting("NANOFAAS_HANDLER_TIMEOUT", defaultHandlerTimeout, maximumHandlerTimeout),
		MaxConcurrentHandlers: intSetting("NANOFAAS_MAX_CONCURRENT_HANDLERS", defaultMaxConcurrentHandlers, maximumConcurrentHandlers),
		MaxInputBytes:         int64Setting("NANOFAAS_MAX_INPUT_BYTES", defaultMaxInputBytes, maximumInputBytes),
		MaxOutputBytes:        int64Setting("NANOFAAS_MAX_OUTPUT_BYTES", defaultMaxOutputBytes, maximumOutputBytes),
		BodyReadTimeout:       durationSetting("NANOFAAS_BODY_READ_TIMEOUT", defaultBodyReadTimeout, maximumBodyReadTimeout),
		ShutdownTimeout:       durationSetting("NANOFAAS_SHUTDOWN_TIMEOUT", defaultShutdownTimeout, maximumShutdownTimeout),
	}
}

func durationSetting(name string, fallback, maximum time.Duration) time.Duration {
	raw := os.Getenv(name)
	if raw == "" {
		return fallback
	}
	if milliseconds, err := strconv.ParseInt(raw, 10, 64); err == nil && milliseconds > 0 &&
		milliseconds <= int64(maximum/time.Millisecond) {
		return time.Duration(milliseconds) * time.Millisecond
	}
	if parsed, err := time.ParseDuration(raw); err == nil && parsed > 0 && parsed <= maximum {
		return parsed
	}
	return fallback
}

func intSetting(name string, fallback, maximum int) int {
	value := int64Setting(name, int64(fallback), int64(maximum))
	if value > int64(^uint(0)>>1) || value > int64(maximum) {
		return fallback
	}
	return int(value)
}

func int64Setting(name string, fallback, maximum int64) int64 {
	raw := os.Getenv(name)
	value, err := strconv.ParseInt(raw, 10, 64)
	if raw == "" || err != nil || value <= 0 || value > maximum {
		return fallback
	}
	return value
}

func normalizedRuntimeSettings(settings RuntimeSettings) RuntimeSettings {
	defaults := RuntimeSettings{
		Port: "8080", HandlerTimeout: defaultHandlerTimeout,
		MaxConcurrentHandlers: defaultMaxConcurrentHandlers,
		MaxInputBytes:         defaultMaxInputBytes, MaxOutputBytes: defaultMaxOutputBytes,
		BodyReadTimeout: defaultBodyReadTimeout,
		ShutdownTimeout: defaultShutdownTimeout,
	}
	mergeRuntimeSettings(&defaults, settings)
	boundRuntimeSettings(&defaults)
	return defaults
}

func boundRuntimeSettings(settings *RuntimeSettings) {
	settings.HandlerTimeout = boundedDuration(settings.HandlerTimeout, defaultHandlerTimeout, maximumHandlerTimeout)
	settings.MaxConcurrentHandlers = boundedInt(settings.MaxConcurrentHandlers, defaultMaxConcurrentHandlers, maximumConcurrentHandlers)
	settings.MaxInputBytes = boundedInt64(settings.MaxInputBytes, defaultMaxInputBytes, maximumInputBytes)
	settings.MaxOutputBytes = boundedInt64(settings.MaxOutputBytes, defaultMaxOutputBytes, maximumOutputBytes)
	settings.BodyReadTimeout = boundedDuration(settings.BodyReadTimeout, defaultBodyReadTimeout, maximumBodyReadTimeout)
	settings.ShutdownTimeout = boundedDuration(settings.ShutdownTimeout, defaultShutdownTimeout, maximumShutdownTimeout)
}

func boundedInt(value, fallback, maximum int) int {
	if value <= 0 || value > maximum {
		return fallback
	}
	return value
}

func boundedInt64(value, fallback, maximum int64) int64 {
	if value <= 0 || value > maximum {
		return fallback
	}
	return value
}

func boundedDuration(value, fallback, maximum time.Duration) time.Duration {
	if value <= 0 || value > maximum {
		return fallback
	}
	return value
}

func mergeRuntimeSettings(target *RuntimeSettings, source RuntimeSettings) {
	overrideString(&target.Port, source.Port)
	overrideString(&target.ExecutionID, source.ExecutionID)
	overrideString(&target.TraceID, source.TraceID)
	overrideString(&target.FunctionHandler, source.FunctionHandler)
	overridePositive(&target.HandlerTimeout, source.HandlerTimeout)
	overridePositive(&target.MaxConcurrentHandlers, source.MaxConcurrentHandlers)
	overridePositive(&target.MaxInputBytes, source.MaxInputBytes)
	overridePositive(&target.MaxOutputBytes, source.MaxOutputBytes)
	overridePositive(&target.BodyReadTimeout, source.BodyReadTimeout)
	overridePositive(&target.ShutdownTimeout, source.ShutdownTimeout)
}

func overrideString(target *string, value string) {
	if value != "" {
		*target = value
	}
}

func overridePositive[T ~int | ~int64](target *T, value T) {
	if value > 0 {
		*target = value
	}
}

func (s RuntimeSettings) ResolveInvocationContext(headerExecutionID, headerTraceID string) InvocationContext {
	executionID := s.ExecutionID
	traceID := s.TraceID

	if strings.TrimSpace(headerExecutionID) != "" {
		executionID = strings.TrimSpace(headerExecutionID)
	}
	if strings.TrimSpace(headerTraceID) != "" {
		traceID = strings.TrimSpace(headerTraceID)
	}

	return InvocationContext{
		ExecutionID: executionID,
		TraceID:     traceID,
	}
}
