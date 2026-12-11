package it.unimib.datai.nanofaas.sdk.runtime;

import it.unimib.datai.nanofaas.common.model.InvocationRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

final class CorpusRuntimeDriver implements AutoCloseable {
    final SaturationRuntimeHarness h;
    final HandlerExecutor handlers;
    final MockMvc mvc;
    CorpusRuntimeDriver(SaturationRuntimeHarness h) {
        this.h = h;
        var config = h.config;
        handlers = new HandlerExecutor(config.path("handlerTimeoutMs").asLong(),
                config.path("maxConcurrentHandlers").asInt());
        RuntimeSettings settings = new RuntimeSettings(null, null, "handler");
        var controller = new InvokeController(new HandlerRegistry(Map.of("handler", h::handle), settings),
                new InvocationRuntimeContextResolver(settings), new ColdStartTracker(), handlers,
                new RuntimePayloadLimits(CorpusTestSupport.MAPPER, config.path("maxOutputBytes").asInt()));
        mvc = MockMvcBuilders.standaloneSetup(controller, new HealthController())
                .addFilters(new RuntimePayloadLimitFilter(config.path("maxInputBytes").asInt(),
                        config.path("bodyReadTimeoutMs").asLong())).build();
    }
    void invoke(SaturationRuntimeHarness.Call call) throws Exception {
        var request = MockMvcRequestBuilders.request(org.springframework.http.HttpMethod.valueOf(
                call.request.path("method").asText()), call.request.path("path").asText());
        request.contentType("application/json");
        if (call.request.path("method").asText().equals("POST")) request.content(call.body);
        var identity = CorpusTestSupport.MAPPER.createObjectNode();
        identity.putNull("executionId");
        for (var pair : Map.of("executionId", "X-Execution-Id", "traceId", "X-Trace-Id",
                "dispatchAttempt", "X-Dispatch-Attempt").entrySet()) {
            if (call.metadata.hasNonNull(pair.getKey())) request.header(pair.getValue(), call.metadata.path(pair.getKey()).asText());
        }
        // Capture what reaches the real MVC boundary, including rejected invocations.
        var built = request.buildRequest(new org.springframework.mock.web.MockServletContext());
        if (built.getHeader("X-Execution-Id") != null) identity.put("executionId", built.getHeader("X-Execution-Id"));
        if (built.getHeader("X-Dispatch-Attempt") != null) identity.put("dispatchAttempt", Integer.parseInt(built.getHeader("X-Dispatch-Attempt")));
        call.receivedIdentity = identity;
        try {
            var response = mvc.perform(request).andReturn().getResponse();
            var observed = CorpusTestSupport.MAPPER.createObjectNode();
            observed.put("connectionOutcome", "response").put("status", response.getStatus());
            observed.set("body", CorpusTestSupport.MAPPER.readTree(response.getContentAsByteArray()));
            var headers = observed.putObject("requiredHeaders");
            for (String name : List.of("content-type", "retry-after")) {
                String value = response.getHeader(name);
                if (value != null) headers.put(name, value);
            }
            call.response = observed;
        } catch (Exception ex) {
            Throwable cause = ex;
            while (cause != null && !(cause instanceof InvocationCancelledException)) cause = cause.getCause();
            if (cause == null) throw ex;
            var observed = CorpusTestSupport.MAPPER.createObjectNode();
            observed.put("connectionOutcome", "client-disconnected").put("status", 0).putNull("body");
            observed.putObject("requiredHeaders");
            call.response = observed;
        }
    }
    void executeFixtureHandler() throws Exception {
        handlers.execute(h::handle, new InvocationRequest(Map.of("id", "fixture"), null));
    }
    int activeHandlers() { return handlers.activeHandlerCount(); }
    void awaitDrain() {
        SaturationRuntimeHarness.until(() -> activeHandlers() == 0);
    }
    void beginStop() { handlers.shutdown(); }
    void stop() { SaturationRuntimeHarness.until(() -> activeHandlers() == 0); }
    boolean isStopped() { return activeHandlers() == 0; }
    boolean healthy() throws Exception {
        return mvc.perform(MockMvcRequestBuilders.get("/health")).andReturn().getResponse().getStatus() == 200;
    }
    @Override public void close() {
        handlers.shutdown();
    }
}
