package it.unimib.datai.nanofaas.cli.http;

import it.unimib.datai.nanofaas.common.model.InvocationRequest;
import it.unimib.datai.nanofaas.common.model.InvocationResponse;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AsyncQueueClientTest {

    private MockWebServer server;

    @BeforeEach
    void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
    }

    @AfterEach
    void tearDown() throws Exception {
        server.shutdown();
    }

    @Test
    void enqueuePostsToExpectedPathWith202() throws Exception {
        server.enqueue(new MockResponse()
                .setResponseCode(202)
                .addHeader("Content-Type", "application/json")
                .setBody("{\"executionId\":\"exec-2\",\"status\":\"queued\"}"));

        var client = new ControlPlaneClient(server.url("/").toString());

        InvocationRequest reqBody = new InvocationRequest(Map.of("key", "val"), null);
        InvocationResponse resp = AsyncQueueClient.enqueue(client, "echo", reqBody, null, null);
        RecordedRequest req = server.takeRequest();

        assertThat(req.getMethod()).isEqualTo("POST");
        assertThat(req.getPath()).isEqualTo("/v1/functions/echo:enqueue");
        assertThat(resp.executionId()).isEqualTo("exec-2");
    }

    @Test
    void enqueueNon202ThrowsControlPlaneHttpException() {
        server.enqueue(new MockResponse()
                .setResponseCode(500)
                .setBody("server error"));

        var client = new ControlPlaneClient(server.url("/").toString());
        InvocationRequest reqBody = new InvocationRequest(Map.of("x", 1), null);

        assertThatThrownBy(() -> AsyncQueueClient.enqueue(client, "echo", reqBody, null, null))
                .isInstanceOf(ControlPlaneHttpException.class)
                .satisfies(ex -> {
                    ControlPlaneHttpException he = (ControlPlaneHttpException) ex;
                    assertThat(he.getStatus()).isEqualTo(500);
                });
    }

    @Test
    void preservesRetryAfterOnOverloadWithoutRetrying() {
        server.enqueue(new MockResponse().setResponseCode(429).addHeader("Retry-After", "5").setBody("busy"));
        var client = new ControlPlaneClient(server.url("/").toString());
        var request = new InvocationRequest(Map.of(), null);
        assertThatThrownBy(() -> AsyncQueueClient.enqueue(client, "echo", request, null, null))
                .isInstanceOf(ControlPlaneHttpException.class)
                .hasMessageContaining("429").hasMessageContaining("Retry-After: 5").hasMessageContaining("busy");
        assertThat(server.getRequestCount()).isOne();
    }
}
