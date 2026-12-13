package it.unimib.datai.nanofaas.concurrencycontrolapi;

import org.junit.jupiter.api.Test;

import java.util.OptionalInt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConcurrencyTargetsTest {

    @Test
    void absentTargetIsDistinctFromAZeroPerPodTarget() {
        ConcurrencyTargets targets = name -> name.equals("per-pod") ? OptionalInt.of(0) : OptionalInt.empty();

        assertTrue(targets.targetInFlightPerPod("function-wide").isEmpty());
        assertEquals(0, targets.targetInFlightPerPod("per-pod").orElseThrow());
    }
}
