package it.unimib.datai.nanofaas.controlplane;

import it.unimib.datai.nanofaas.controlplaneapi.capacity.QueueFullException;
import it.unimib.datai.nanofaas.controlplaneapi.service.AdmissionRejectedException;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Rejection is a control-flow signal, not a fault: each of these becomes a 429 and
 * nobody reads the stack. Under overload they are thrown more often than requests
 * are served - 590/s against 299 dispatches at the peak of the comparison profile -
 * and every fill-in walks a Reactor stack tens of frames deep.
 */
class RejectionExceptionsTest {

    @Test
    void rejectionsCarryNoStackTrace() {
        assertThat(new QueueFullException().getStackTrace()).isEmpty();
        assertThat(new AdmissionRejectedException(AdmissionRejectedException.Pressure.CAPACITY,
                        Map.of("Retry-After", "1", "X-Queue-Reject-Reason", "depth")).getStackTrace()).isEmpty();
    }

    @Test
    void theSyncRejectionStillCarriesWhatTheResponseNeeds() {
        AdmissionRejectedException rejected = new AdmissionRejectedException(AdmissionRejectedException.Pressure.WAIT,
                        Map.of("Retry-After", "7", "X-Queue-Reject-Reason", "est_wait"));

        assertThat(rejected.pressure()).isEqualTo(AdmissionRejectedException.Pressure.WAIT);
        assertThat(rejected.responseHeaders()).containsEntry("Retry-After", "7");
    }
}
