package it.unimib.datai.nanofaas.sdk;

import it.unimib.datai.nanofaas.sdk.runtime.CallbackClient;
import it.unimib.datai.nanofaas.sdk.runtime.HandlerRegistry;
import it.unimib.datai.nanofaas.sdk.runtime.RuntimeSettings;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** #354 B01, B02, B05: Spring SDK callback delivery against the shared runtime contract. */
@SpringBootTest(classes = CallbackRuntimeParityTest.TestApp.class,
        properties = "NANOFAAS_MAX_CALLBACK_PAYLOAD_BYTES=512")
@AutoConfigureMockMvc
class CallbackRuntimeParityTest {
    static final MockWebServer receiver = startReceiver();

    @SpringBootApplication
    static class TestApp {
    }

    @MockitoBean
    HandlerRegistry handlerRegistry;

    @Autowired
    MockMvc mvc;

    @DynamicPropertySource
    static void callbackUrl(DynamicPropertyRegistry registry) {
        registry.add("CALLBACK_URL", () -> receiver.url("/complete").toString());
    }

    @AfterAll
    static void stop() throws IOException {
        receiver.shutdown();
    }

    private static MockWebServer startReceiver() {
        try {
            var server = new MockWebServer();
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** B02: the documented environment limit applies, with an error callback inside it. */
    @Test
    void anOutputOverTheEnvironmentCallbackLimitIsAnErrorWithABoundedCallback() throws Exception {
        receiver.enqueue(new MockResponse().setResponseCode(204));
        when(handlerRegistry.resolve()).thenReturn(request -> Map.of("words", "word-extra ".repeat(70)));

        mvc.perform(post("/invoke").header("X-Execution-Id", "large-sdk-01")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"input\":\"x\"}"))
                .andExpect(status().is5xxServerError());

        RecordedRequest callback = receiver.takeRequest(5, TimeUnit.SECONDS);
        assertThat(callback).as("an error callback is still delivered").isNotNull();
        assertThat(callback.getBodySize()).isLessThanOrEqualTo(512);
        assertThat(callback.getBody().readUtf8()).contains("\"success\":false");
    }

    /** B01: five configured attempts reach the fifth, past the end of the delay table. */
    @Test
    void aFifthAttemptIsMadeWhenFiveAreConfigured() throws Exception {
        try (var server = new MockWebServer()) {
            for (int i = 0; i < 4; i++) server.enqueue(new MockResponse().setResponseCode(503));
            server.enqueue(new MockResponse().setResponseCode(204));
            var client = new CallbackClient(RestClient.create(),
                    new RuntimeSettings(null, null, server.url("/complete").toString(), null),
                    new ObjectMapper(), 4096, 5);

            assertThat(client.sendSerializedResult("retry5-java-01", "{}".getBytes(), null, null)).isTrue();
            assertThat(server.getRequestCount()).isEqualTo(5);
        }
    }

    /** B05: a final redirect is not delivery; it is retried like Lite, Go and Rust. */
    @Test
    void aRedirectIsNotADelivery() throws Exception {
        try (var server = new MockWebServer()) {
            for (int i = 0; i < 2; i++) server.enqueue(new MockResponse().setResponseCode(302));
            var client = new CallbackClient(RestClient.create(),
                    new RuntimeSettings(null, null, server.url("/complete").toString(), null),
                    new ObjectMapper(), 4096, 2);

            assertThat(client.sendSerializedResult("redirect-java-01", "{}".getBytes(), null, null)).isFalse();
            assertThat(server.getRequestCount()).isEqualTo(2);
        }
    }
}
