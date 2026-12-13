package it.unimib.datai.nanofaas.modules.containerdeploymentprovider.api;

import it.unimib.datai.nanofaas.deploymentproviderapi.ManagedTargetResolution;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ManagedTargetResolutionContractTest {

    @Test
    void distinguishesUnsupportedReservationFromSupportedButUnavailableBackend() {
        assertFalse(ManagedTargetResolution.UNSUPPORTED.supported());
        assertNull(ManagedTargetResolution.UNSUPPORTED.target());

        assertTrue(ManagedTargetResolution.UNAVAILABLE.supported());
        assertNull(ManagedTargetResolution.UNAVAILABLE.target());
    }
}
