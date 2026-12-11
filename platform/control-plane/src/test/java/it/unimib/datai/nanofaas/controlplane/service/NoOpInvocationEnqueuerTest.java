package it.unimib.datai.nanofaas.controlplane.service;

import it.unimib.datai.nanofaas.controlplaneapi.service.InvocationEnqueuer;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class NoOpInvocationEnqueuerTest {

    @Test
    void noOpIsAnEnumSingleton() {
        InvocationEnqueuer enqueuer = NoOpInvocationEnqueuer.INSTANCE;

        assertThat(enqueuer.getClass().isEnum()).isTrue();
        assertThat(NoOpInvocationEnqueuer.values()).containsExactly(NoOpInvocationEnqueuer.INSTANCE);
    }

    @Test
    void enabledReturnsFalse() {
        InvocationEnqueuer enqueuer = NoOpInvocationEnqueuer.INSTANCE;

        assertThat(enqueuer.supportsAsync()).isFalse();
    }

    @Test
    void enqueueThrows() {
        InvocationEnqueuer enqueuer = NoOpInvocationEnqueuer.INSTANCE;

        assertThatThrownBy(() -> enqueuer.enqueue(null))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessage("Async queue module not loaded");
    }

    @Test
    void admissionDoesNotExposeDispatchOwnership() {
        assertThat(NoOpInvocationEnqueuer.INSTANCE.queueStrategy()).isEqualTo(InvocationEnqueuer.QueueStrategy.DIRECT);
        assertThat(InvocationEnqueuer.class.getMethods()).noneMatch(method -> method.getName().contains("Slot"));
    }
}
