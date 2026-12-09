package it.unimib.datai.nanofaas.sdk.runtime;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

import java.net.http.HttpClient;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CallbackClientDeadlineTest {
    @Test
    void fifthConfiguredAttemptUsesTheLastBackoffAndDelivers() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            for (int attempt = 0; attempt < 4; attempt++) {
                server.enqueue(new MockResponse().setResponseCode(503));
            }
            server.enqueue(new MockResponse().setResponseCode(204));
            server.start();
            HttpClientConfig config = new HttpClientConfig(1000);
            try (HttpClient http = config.callbackHttpClient()) {
                CallbackClient client = new CallbackClient(config.restClient(http),
                        new RuntimeSettings(null, null, server.url("/callbacks").toString(), "handler"),
                        new ObjectMapper(), 1024, 5);
                assertTrue(client.sendResult("execution", CallbackPayload.error("ERR", "failed"), "trace", "3"));
                assertEquals(5, server.getRequestCount());
                for (int i = 0; i < 5; i++) {
                    var request = server.takeRequest(1, TimeUnit.SECONDS);
                    assertEquals("/callbacks/execution:complete", request.getPath());
                    assertEquals("3", request.getHeader("X-Dispatch-Attempt"));
                }
            }
        }
    }

    @Test
    void configuredAttemptCountAndReadDeadlineBoundCallbackRetention() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(500));
            server.enqueue(new MockResponse().setResponseCode(500));
            server.start();
            HttpClientConfig config = new HttpClientConfig(500);
            HttpClient http = config.callbackHttpClient();
            RestClient rest = config.restClient(http);
            CallbackClient client = new CallbackClient(rest,
                    new RuntimeSettings("execution", null, server.url("/callbacks").toString(), "handler"),
                    new ObjectMapper(), 1_024, 2);
            assertFalse(client.sendResult("execution", CallbackPayload.error("ERR", "failed"), null));
            assertEquals(2, server.getRequestCount());
            http.close();
        }

        try (MockWebServer stalled = new MockWebServer()) {
            stalled.enqueue(new MockResponse().setHeadersDelay(1, TimeUnit.SECONDS));
            stalled.start();
            HttpClientConfig config = new HttpClientConfig(40);
            HttpClient http = config.callbackHttpClient();
            CallbackClient client = new CallbackClient(config.restClient(http),
                    new RuntimeSettings("execution", null, stalled.url("/callbacks").toString(), "handler"),
                    new ObjectMapper(), 1_024, 1);
            long started = System.nanoTime();

            assertFalse(client.sendResult("execution", CallbackPayload.error("ERR", "failed"), null));
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 700);
            http.close();
        }
    }
}
