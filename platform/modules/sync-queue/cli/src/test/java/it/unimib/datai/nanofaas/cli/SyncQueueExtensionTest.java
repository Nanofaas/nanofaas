package it.unimib.datai.nanofaas.cli;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;

import java.io.PrintWriter;
import java.io.StringWriter;

import static org.assertj.core.api.Assertions.assertThat;

class SyncQueueExtensionTest {
    @Test
    void reportsQueueRejectionAndRetryDelayWithoutRetrying() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(429)
                    .addHeader("Retry-After", "3").addHeader("X-Queue-Reject-Reason", "FULL"));
            var cli = NanofaasCli.commandLine();
            var err = new StringWriter();
            cli.setErr(new PrintWriter(err));
            assertThat(cli.execute("--endpoint", server.url("/").toString(), "invoke", "echo", "-d", "{}"))
                    .isEqualTo(1);
            assertThat(err.toString()).contains("429", "FULL", "Retry-After: 3");
            assertThat(server.getRequestCount()).isOne();
            assertThat(server.takeRequest().getPath()).isEqualTo("/v1/functions/echo:invoke");
        }
    }
}
