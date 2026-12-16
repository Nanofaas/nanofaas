package it.unimib.datai.nanofaas.sdk.runtime;

import it.unimib.datai.nanofaas.common.model.ExecutionMode;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.common.model.InvocationRequest;
import it.unimib.datai.nanofaas.common.runtime.FunctionHandler;
import it.unimib.datai.nanofaas.common.runtime.HandlerResponse;
import it.unimib.datai.nanofaas.controlplane.dispatch.ExternalDispatcher;
import it.unimib.datai.nanofaas.executionruntimeapi.InvocationKind;
import it.unimib.datai.nanofaas.executionruntimeapi.InvocationTask;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class DispatcherContractTest {
    private static final String STATUS_MARKER = "X-NanoFaaS-Function-Status";

    @Test
    void markedTextPlainResponseIsTheControlPlaneResult() throws Exception {
        var registry = mock(HandlerRegistry.class);
        FunctionHandler handler = request -> HandlerResponse.of("hello", 202, Map.of("Content-Type", "text/plain"));
        when(registry.resolve()).thenReturn(handler);
        var resolver = mock(InvocationRuntimeContextResolver.class);
        when(resolver.resolve(any(), any())).thenReturn(new InvocationRuntimeContext("exec-id", null));
        var executor = new HandlerExecutor(5000);
        try (var server = new MockWebServer()) {
            var controller = new InvokeController(registry, resolver, mock(ColdStartTracker.class), executor);
            var wire = MockMvcBuilders.standaloneSetup(controller).build()
                    .perform(post("/invoke").header("X-Execution-Id", "exec-id")
                            .contentType(MediaType.APPLICATION_JSON).content("{\"input\":{}}"))
                    .andExpect(status().isAccepted())
                    .andExpect(header().string(STATUS_MARKER, "true"))
                    .andReturn().getResponse();

            server.enqueue(new MockResponse().setResponseCode(wire.getStatus()).setBody(wire.getContentAsString())
                    .addHeader("Content-Type", wire.getContentType()).addHeader(STATUS_MARKER, wire.getHeader(STATUS_MARKER)));
            server.start();
            var spec = new FunctionSpec("echo", "image", List.of(), Map.of(), null,
                    5000, 1, 10, 0, server.url("/invoke").toString(), ExecutionMode.EXTERNAL, null, null, null);
            var task = new InvocationTask("exec-id", "echo", spec, new InvocationRequest("p", Map.of()),
                    null, null, Instant.now(), 1, InvocationKind.SYNC);
            var answer = new ExternalDispatcher(WebClient.create()).dispatch(task).get(5, TimeUnit.SECONDS).result();
            assertTrue(answer.success());
            assertEquals("hello", answer.output());
            assertEquals(202, answer.statusCode());
            assertTrue(MediaType.TEXT_PLAIN.isCompatibleWith(MediaType.parseMediaType(answer.headers().get("Content-Type"))));
        } finally {
            executor.shutdown();
        }
    }
}
