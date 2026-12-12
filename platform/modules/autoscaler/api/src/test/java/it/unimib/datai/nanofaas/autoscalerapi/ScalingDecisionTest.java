package it.unimib.datai.nanofaas.autoscalerapi;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ScalingDecisionTest {

    @Test
    void limitedReportsWhenReplicaBoundsChangeTheRecommendation() {
        ScalingDecision capped = new ScalingDecision(2, 8, 4, 3, 4.0, false);
        ScalingDecision uncapped = new ScalingDecision(2, 4, 4, 3, 2.0, false);

        assertTrue(capped.limited());
        assertFalse(uncapped.limited());
    }
}
