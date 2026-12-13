package it.unimib.datai.nanofaas.execution;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import it.unimib.datai.nanofaas.executionruntimeapi.TicketId;
import org.junit.jupiter.api.Test;

class TicketIdTest {
    @Test
    void ticketIdRejectsBlankExecutionIdOrNonPositiveAttempt() {
        assertThatThrownBy(() -> new TicketId(null, 1)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new TicketId("", 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TicketId("e1", 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TicketId("e1", -1)).isInstanceOf(IllegalArgumentException.class);
    }
}
