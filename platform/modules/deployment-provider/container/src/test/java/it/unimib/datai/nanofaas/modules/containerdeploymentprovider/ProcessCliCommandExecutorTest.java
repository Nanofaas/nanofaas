package it.unimib.datai.nanofaas.modules.containerdeploymentprovider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ProcessCliCommandExecutorTest {

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void run_timeoutReturnsFailure() {
        ProcessCliCommandExecutor executor = new ProcessCliCommandExecutor(Duration.ofMillis(100));

        ExecutionResult result = executor.run(List.of("/bin/sh", "-c", "sleep 2"));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.output()).contains("Timed out");
    }

    /** #310: a child whose output exceeds the pipe buffer must be drained, not left blocked until the deadline. */
    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void run_drainsOutputLargerThanThePipeWhileWaiting() {
        ProcessCliCommandExecutor executor = new ProcessCliCommandExecutor(Duration.ofSeconds(5));

        ExecutionResult result = executor.run(List.of("sh", "-c", "head -c 262144 /dev/zero | tr '\\0' x"));

        assertThat(result.exitCode()).isZero();
        assertThat(result.output()).hasSize(262144);
    }
}
