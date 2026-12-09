package it.unimib.datai.nanofaas.cli.commands.exec;

import it.unimib.datai.nanofaas.cli.commands.RootCommand;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import picocli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;

import static org.assertj.core.api.Assertions.assertThat;

class ExecGetCommandTest {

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
    void basicGetPrintsJson() throws Exception {
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("{\"executionId\":\"exec-1\",\"status\":\"success\"}"));

        RootCommand root = new RootCommand();
        CommandLine cli = new CommandLine(root);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream prev = System.out;
        System.setOut(new PrintStream(out));
        try {
            int exit = cli.execute(
                    "--endpoint", server.url("/").toString(),
                    "exec", "get", "exec-1"
            );
            assertThat(exit).isZero();
        } finally {
            System.setOut(prev);
        }

        RecordedRequest req = server.takeRequest();
        assertThat(req.getMethod()).isEqualTo("GET");
        assertThat(req.getPath()).isEqualTo("/v1/executions/exec-1");
        assertThat(out.toString()).contains("\"executionId\":\"exec-1\"");
    }

    @Test
    void watchWithTerminalStateExitsImmediately() {
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("{\"executionId\":\"exec-2\",\"status\":\"success\"}"));

        RootCommand root = new RootCommand();
        CommandLine cli = new CommandLine(root);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream prev = System.out;
        System.setOut(new PrintStream(out));
        try {
            int exit = cli.execute(
                    "--endpoint", server.url("/").toString(),
                    "exec", "get", "exec-2", "--watch"
            );
            assertThat(exit).isZero();
        } finally {
            System.setOut(prev);
        }

        // Only 1 request should have been made since status is already terminal
        assertThat(server.getRequestCount()).isEqualTo(1);
        assertThat(out.toString()).contains("\"status\":\"success\"");
    }

    @Test
    void watchPollsUntilTerminal() {
        // First poll: "running" (non-terminal)
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("{\"executionId\":\"exec-3\",\"status\":\"running\"}"));
        // Second poll: "error" (terminal)
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("{\"executionId\":\"exec-3\",\"status\":\"error\"}"));

        RootCommand root = new RootCommand();
        CommandLine cli = new CommandLine(root);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream prev = System.out;
        System.setOut(new PrintStream(out));
        try {
            int exit = cli.execute(
                    "--endpoint", server.url("/").toString(),
                    "exec", "get", "exec-3",
                    "--watch", "--interval", "PT0.1S", "--timeout", "PT10S"
            );
            assertThat(exit).isZero();
        } finally {
            System.setOut(prev);
        }

        assertThat(server.getRequestCount()).isEqualTo(2);
        String output = out.toString();
        assertThat(output)
                .contains("\"status\":\"running\"")
                .contains("\"status\":\"error\"");
    }

    @Test
    void watchExitsOnTimeoutTerminalState() {
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("{\"executionId\":\"exec-4\",\"status\":\"timeout\"}"));

        RootCommand root = new RootCommand();
        CommandLine cli = new CommandLine(root);

        int exit = cli.execute(
                "--endpoint", server.url("/").toString(),
                "exec", "get", "exec-4", "--watch"
        );
        assertThat(exit).isZero();
        assertThat(server.getRequestCount()).isEqualTo(1);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"P1Dt", "P1DT", "pt", "PT"})
    void watchRejectsATimeSeparatorWithoutTimeComponentsBeforeContactingTheServer(String incomplete) {
        server.enqueue(new MockResponse().setResponseCode(200).addHeader("Content-Type", "application/json")
                .setBody("{\"executionId\":\"exec-6\",\"status\":\"success\"}"));
        CommandLine cli = new CommandLine(new RootCommand());

        assertThat(cli.execute("--endpoint", server.url("/").toString(), "exec", "get", "exec-6",
                "--watch", "--interval", incomplete)).isNotZero();
        assertThat(cli.execute("--endpoint", server.url("/").toString(), "exec", "get", "exec-6",
                "--watch", "--timeout", incomplete)).isNotZero();
        assertThat(server.getRequestCount()).isZero();
    }

    @Test
    void watchDeadlineExceededExitsNonZero() {
        // Always return non-terminal status
        for (int i = 0; i < 20; i++) {
            server.enqueue(new MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "application/json")
                    .setBody("{\"executionId\":\"exec-5\",\"status\":\"running\"}"));
        }

        RootCommand root = new RootCommand();
        CommandLine cli = new CommandLine(root);

        int exit = cli.execute(
                "--endpoint", server.url("/").toString(),
                "exec", "get", "exec-5",
                "--watch", "--interval", "PT0.05S", "--timeout", "PT0.2S"
        );
        assertThat(exit).isNotZero();
    }

    /** #327: the watch ends at its deadline: no poll after it, no full interval slept past it, no response awaited past it. */
    @Test
    void watchStopsAtItsDeadline() {
        String queued = "{\"executionId\":\"synthetic\",\"status\":\"queued\"}";
        server.enqueue(new MockResponse().addHeader("Content-Type", "application/json").setBody(queued)
                .setHeadersDelay(3, java.util.concurrent.TimeUnit.SECONDS));
        assertWatchTimesOut("PT0.05S");

        server.enqueue(new MockResponse().addHeader("Content-Type", "application/json").setBody(queued));
        server.enqueue(new MockResponse().addHeader("Content-Type", "application/json")
                .setBody("{\"executionId\":\"synthetic\",\"status\":\"success\"}"));
        assertWatchTimesOut("PT1S");
        assertThat(server.getRequestCount()).as("no poll after the deadline").isEqualTo(2);
    }

    private void assertWatchTimesOut(String interval) {
        var err = new java.io.StringWriter();
        CommandLine cli = new CommandLine(new RootCommand()).setErr(new java.io.PrintWriter(err));
        long started = System.nanoTime();
        int exit = cli.execute("--endpoint", server.url("/").toString(), "exec", "get", "synthetic",
                "--watch", "--interval", interval, "--timeout", "PT0.4S");
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;
        assertThat(exit).isNotZero();
        assertThat(err.toString()).contains("Timeout waiting for execution: synthetic");
        assertThat(elapsedMs).isLessThan(900);
    }
}
