package it.unimib.datai.nanofaas.controlplane.deployment;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DeploymentWakeUpPropertiesTest {
    /** #329: the wake-up converts both durations to nanoseconds, so a longer one must fail at startup, by name. */
    @Test
    void durationsBeyondTheNanosecondRangeAreRejectedByName() {
        Duration tooLong = Duration.parse("PT2562048H");
        Duration longest = Duration.ofNanos(Long.MAX_VALUE);

        assertThatThrownBy(() -> new DeploymentWakeUpProperties(tooLong, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("nanofaas.deployment.wakeup.timeout");
        assertThatThrownBy(() -> new DeploymentWakeUpProperties(null, tooLong))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("nanofaas.deployment.wakeup.poll-interval");
        assertThatCode(() -> new DeploymentWakeUpProperties(longest, longest)).doesNotThrowAnyException();
    }
}
