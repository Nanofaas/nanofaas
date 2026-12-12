package it.unimib.datai.nanofaas.cli;

import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;

import java.io.PrintWriter;
import java.io.StringWriter;

import static org.assertj.core.api.Assertions.assertThat;

class CliCompositionTest {
    @Test
    void helpAndClasspathMatchTheSelectedModulesOffline() throws Exception {
        boolean offload = Boolean.getBoolean("cli.offload");
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            var cli = NanofaasCli.commandLine();
            var output = new StringWriter();
            cli.setOut(new PrintWriter(output, true));
            cli.setErr(new PrintWriter(new StringWriter()));
            String endpoint = server.url("/").toString();
            assertThat(cli.execute("--endpoint", endpoint, "--help")).isZero();
            assertThat(output.toString()).contains("invoke", "fn");
            assertThat(output.toString().contains("offload")).isEqualTo(offload);
            var resource = getClass().getResource("commands/offload/OffloadCommand.class");
            assertThat(resource != null).isEqualTo(offload);
            if (!offload) {
                assertThat(cli.execute("--endpoint", endpoint, "offload", "status")).isEqualTo(2);
            }
            assertThat(server.getRequestCount()).isZero();
        }
    }
}
