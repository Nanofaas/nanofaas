package it.unimib.datai.nanofaas.modules.containerdeploymentprovider;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

final class ProcessCliCommandExecutor implements CliCommandExecutor {

    private static final Logger log = LoggerFactory.getLogger(ProcessCliCommandExecutor.class);

    private final Duration timeout;

    ProcessCliCommandExecutor() {
        this(Duration.ofMinutes(2));
    }

    ProcessCliCommandExecutor(Duration timeout) {
        this.timeout = timeout == null || timeout.isNegative() || timeout.isZero()
                ? Duration.ofMinutes(2)
                : timeout;
    }

    @Override
    public ExecutionResult run(List<String> command) {
        if (log.isDebugEnabled()) {
            log.debug("Executing CLI command: {}", String.join(" ", command));
        }

        ProcessBuilder processBuilder = new ProcessBuilder(command);
        processBuilder.redirectErrorStream(true);
        try {
            Process process = processBuilder.start();
            // Drained while the child runs: a child whose output fills the pipe blocks on its write
            // and never exits, so reading only after waitFor turns a success into a timeout.
            CompletableFuture<String> output = new CompletableFuture<>();
            Thread.ofVirtual().start(() -> output.complete(readOutput(process)));
            long deadline = System.nanoTime() + timeout.toNanos();
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                return timedOut(process, output, "");
            }
            try {
                // A grandchild can hold the pipe open after the child exits; the deadline covers that too.
                String text = output.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                return new ExecutionResult(process.exitValue(), text);
            } catch (TimeoutException _) {
                return timedOut(process, output, " reading its output");
            } catch (ExecutionException impossible) {
                return ExecutionResult.failure(1, impossible.getMessage());
            }
        } catch (IOException e) {
            return ExecutionResult.failure(1, e.getMessage());
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return ExecutionResult.failure(1, "Interrupted while running command");
        }
    }

    private ExecutionResult timedOut(Process process, CompletableFuture<String> output, String what)
            throws InterruptedException {
        process.destroy();
        if (process.isAlive()) {
            process.destroyForcibly();
        }
        process.waitFor(5, TimeUnit.SECONDS);
        String partial;
        try {
            partial = output.get(5, TimeUnit.SECONDS);
        } catch (ExecutionException | TimeoutException _) {
            partial = "";
        }
        return ExecutionResult.failure(124, ("Timed out after " + timeout.toMillis() + "ms" + what
                + (partial.isBlank() ? "" : ": " + partial)).trim());
    }

    private static String readOutput(Process process) {
        try {
            return new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        } catch (IOException _) {
            return "";
        }
    }
}
