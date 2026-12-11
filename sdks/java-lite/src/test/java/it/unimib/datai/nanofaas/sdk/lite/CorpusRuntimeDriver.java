package it.unimib.datai.nanofaas.sdk.lite;

import it.unimib.datai.nanofaas.common.model.InvocationRequest;
import it.unimib.datai.nanofaas.common.runtime.FunctionHandler;
import it.unimib.datai.nanofaas.sdk.lite.handler.InvokeHandler;
import it.unimib.datai.nanofaas.sdk.lite.handler.HealthHandler;
import it.unimib.datai.nanofaas.sdk.lite.metrics.RuntimeMetrics;
import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.time.Duration;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

final class CorpusRuntimeDriver implements AutoCloseable {
    final SaturationRuntimeHarness h;
    final Object limits;
    final InvokeHandler handler;
    final RuntimeMetrics metrics = new RuntimeMetrics("corpus");

    CorpusRuntimeDriver(SaturationRuntimeHarness h) throws Exception {
        this.h = h;
        var c = h.config;
        Class<?> limitsType = Class.forName("it.unimib.datai.nanofaas.sdk.lite.handler.RuntimeLimits");
        var constructor = limitsType.getDeclaredConstructor(int.class, int.class, int.class, int.class, int.class);
        constructor.setAccessible(true);
        limits = constructor.newInstance(c.path("maxConcurrentHandlers").asInt(),
                c.path("maxInputBytes").asInt(), c.path("maxOutputBytes").asInt(),
                c.path("bodyReadTimeoutMs").asInt(), c.path("shutdownTimeoutMs").asInt());
        var handlerConstructor = InvokeHandler.class.getDeclaredConstructor(FunctionHandler.class,
                RuntimeMetrics.class, com.fasterxml.jackson.databind.ObjectMapper.class,
                String.class, long.class, limitsType);
        handlerConstructor.setAccessible(true);
        handler = handlerConstructor.newInstance((FunctionHandler) h::handle, metrics,
                CorpusTestSupport.MAPPER, "corpus", c.path("handlerTimeoutMs").asLong(), limits);
    }
    void invoke(SaturationRuntimeHarness.Call call) throws Exception {
        MemoryExchange exchange = new MemoryExchange(call);
        var identity = CorpusTestSupport.MAPPER.createObjectNode();
        identity.putNull("executionId");
        String execution = exchange.getRequestHeaders().getFirst("X-Execution-Id");
        if (execution != null) identity.put("executionId", execution);
        String dispatch = exchange.getRequestHeaders().getFirst("X-Dispatch-Attempt");
        if (dispatch != null) identity.put("dispatchAttempt", Integer.parseInt(dispatch));
        call.receivedIdentity = identity;
        if (exchange.getRequestURI().getPath().equals("/health")) new HealthHandler().handle(exchange);
        else handler.handle(exchange);
        var response = CorpusTestSupport.MAPPER.createObjectNode();
        response.put("connectionOutcome", exchange.status == 0 ? "client-disconnected" : "response");
        response.put("status", exchange.status);
        response.set("body", exchange.output.size() == 0 ? CorpusTestSupport.MAPPER.nullNode()
                : CorpusTestSupport.MAPPER.readTree(exchange.output.toByteArray()));
        var headers = response.putObject("requiredHeaders");
        for (String name : List.of("content-type", "retry-after")) {
            String value = exchange.getResponseHeaders().getFirst(name);
            if (value != null) headers.put(name, value);
        }
        assertTrue(exchange.closed, "runtime must finish the exchange");
        call.response = response;
    }
    void executeFixtureHandler() throws Exception {
        call(handler, "invokeWithTimeout", new Class<?>[]{InvocationRequest.class},
                new InvocationRequest(Map.of("id", "fixture"), null));
    }
    int activeHandlers() {
        try { return ((Number) call(limits, "activeHandlers", new Class<?>[]{})).intValue(); }
        catch (Exception ex) { throw new AssertionError(ex); }
    }
    void awaitDrain() { SaturationRuntimeHarness.until(() -> activeHandlers() == 0); }
    void beginStop() { handler.beginStop(); }
    void stop() { handler.shutdown(Duration.ofMillis(h.config.path("shutdownTimeoutMs").asLong())); }
    boolean isStopped() { return activeHandlers() == 0; }
    boolean healthy() throws Exception {
        MemoryExchange exchange = new MemoryExchange(null);
        new HealthHandler().handle(exchange);
        return exchange.status == 200;
    }
    @Override public void close() {
        handler.shutdown(Duration.ofSeconds(1));
    }
    static Object call(Object target, String name, Class<?>[] types, Object... args) throws Exception {
        var method = target.getClass().getDeclaredMethod(name, types);
        method.setAccessible(true);
        try { return method.invoke(target, args); }
        catch (java.lang.reflect.InvocationTargetException ex) {
            if (ex.getCause() instanceof Exception cause) throw cause;
            if (ex.getCause() instanceof Error cause) throw cause;
            throw ex;
        }
    }
    /** Captures real HttpHandler output; cancellation interrupts the owned request thread. */
    private static final class MemoryExchange extends HttpExchange {
        final Headers requestHeaders = new Headers(), responseHeaders = new Headers();
        final ByteArrayInputStream input;
        final ByteArrayOutputStream output = new ByteArrayOutputStream();
        final String method, path;
        int status;
        boolean closed;
        MemoryExchange(SaturationRuntimeHarness.Call call) {
            method = call == null ? "GET" : call.request.path("method").asText();
            path = call == null ? "/health" : call.request.path("path").asText();
            input = new ByteArrayInputStream(call == null ? new byte[0] : call.body);
            requestHeaders.set("Content-Type", "application/json");
            if (call != null) {
                for (var pair : Map.of("executionId", "X-Execution-Id", "traceId", "X-Trace-Id",
                        "dispatchAttempt", "X-Dispatch-Attempt").entrySet())
                    if (call.metadata.hasNonNull(pair.getKey()))
                        requestHeaders.set(pair.getValue(), call.metadata.path(pair.getKey()).asText());
            }
        }
        @Override public Headers getRequestHeaders() { return requestHeaders; }
        @Override public Headers getResponseHeaders() { return responseHeaders; }
        @Override public URI getRequestURI() { return URI.create(path); }
        @Override public String getRequestMethod() { return method; }
        @Override public HttpContext getHttpContext() { return null; }
        @Override public void close() { closed = true; }
        @Override public InputStream getRequestBody() { return input; }
        @Override public OutputStream getResponseBody() { return output; }
        @Override public void sendResponseHeaders(int code, long length) { status = code; }
        @Override public InetSocketAddress getRemoteAddress() { return new InetSocketAddress(0); }
        @Override public int getResponseCode() { return status; }
        @Override public InetSocketAddress getLocalAddress() { return new InetSocketAddress(0); }
        @Override public String getProtocol() { return "HTTP/1.1"; }
        @Override public Object getAttribute(String name) { return null; }
        @Override public void setAttribute(String name, Object value) { /* no-op: this test double ignores the call */ }
        @Override public void setStreams(InputStream input, OutputStream output) { throw new UnsupportedOperationException(); }
        @Override public HttpPrincipal getPrincipal() { return null; }
    }
}
