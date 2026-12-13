package it.unimib.datai.nanofaas.modules.containerddeploymentprovider.api;

import it.unimib.datai.nanofaas.deploymentproviderapi.PartialDeprovisionException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PartialDeprovisionContractTest {

    @Test
    void reportsRemainingOwnershipAndRetainsEveryRemovalFailure() {
        List<String> remaining = new ArrayList<>(List.of("container:fn-r1"));
        IllegalStateException firstFailure = new IllegalStateException("stop failed");
        IllegalArgumentException secondFailure = new IllegalArgumentException("network cleanup failed");

        PartialDeprovisionException exception = new PartialDeprovisionException(
                "fn", "containerd", remaining, List.of(firstFailure, secondFailure));
        remaining.clear();

        assertEquals(List.of("container:fn-r1"), exception.remainingResources());
        assertEquals(firstFailure, exception.getCause());
        assertEquals(List.of(secondFailure), List.of(exception.getSuppressed()));
        assertEquals("fn", exception.functionName());
        assertEquals("containerd", exception.backendId());
        assertThrows(UnsupportedOperationException.class, () -> exception.remainingResources().clear());
    }
}
