package it.unimib.datai.nanofaas.cli.commands.exec;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.unimib.datai.nanofaas.cli.commands.RootCommand;
import it.unimib.datai.nanofaas.cli.http.ControlPlaneHttpException;
import it.unimib.datai.nanofaas.common.model.ExecutionStatus;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import java.io.IOException;
import java.time.Duration;

@SuppressWarnings("java:S106") // CLI product output must go to stdout for pipes/scripts; a logger is wrong here.
@Command(name = "get", mixinStandardHelpOptions = true, description = "Get execution status/result.")
public class ExecGetCommand implements Runnable {

    @picocli.CommandLine.ParentCommand
    ExecCommand parent;

    @Parameters(index = "0", description = "Execution ID")
    String executionId;

    @Option(names = {"--watch"}, description = "Poll until execution reaches a terminal state.")
    boolean watch;

    @Option(names = {"--interval"}, description = "Polling interval (e.g., PT1S). Default: PT1S")
    String interval = "PT1S";

    @Option(names = {"--timeout"}, description = "Max time to watch (e.g., PT30S). Default: PT5M")
    String timeout = "PT5M";

    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();

    @Override
    public void run() {
        RootCommand root = parent.root;
        if (!watch) {
            print(root.controlPlaneClient().getExecution(executionId));
            return;
        }

        Duration pollEvery = duration(interval);
        Duration max = duration(timeout);
        long deadline = System.nanoTime() + max.toNanos();

        // The deadline bounds every step: no poll starts after it, no response is awaited past it, and the
        // sleep before the next poll is cut to what remains (#327).
        while (true) {
            ExecutionStatus st;
            try {
                st = root.controlPlaneClient().getExecution(executionId, remaining(deadline));
            } catch (ControlPlaneHttpException e) {
                if (e.getCause() instanceof java.net.http.HttpTimeoutException) throw timedOut();
                throw e;
            }
            print(st);
            if (isTerminal(st.status())) {
                return;
            }
            try {
                Thread.sleep(Math.min(pollEvery.toMillis(), remaining(deadline).toMillis()));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while watching execution", e);
            }
        }
    }

    /** What is left before {@code deadline}; once it has passed, the watch has timed out. */
    private Duration remaining(long deadline) {
        long nanos = deadline - System.nanoTime();
        if (nanos <= 0) {
            throw timedOut();
        }
        return Duration.ofNanos(nanos);
    }

    private IllegalStateException timedOut() {
        return new IllegalStateException("Timeout waiting for execution: " + executionId);
    }

    /** Duration.parse accepts a trailing lowercase "t" with no time part (P1Dt); ISO 8601 does not. */
    private static Duration duration(String text) {
        if (text.endsWith("t") || text.endsWith("T")) {
            throw new IllegalArgumentException("Invalid ISO-8601 duration (time separator without time): " + text);
        }
        return Duration.parse(text);
    }

    private void print(ExecutionStatus st) {
        try {
            System.out.println(json.writeValueAsString(st));
        } catch (IOException e) {
            throw new IllegalStateException("Failed to write JSON", e);
        }
    }

    private static boolean isTerminal(String status) {
        if (status == null) {
            return false;
        }
        return switch (status) {
            case "success", "error", "timeout" -> true;
            default -> false;
        };
    }
}
