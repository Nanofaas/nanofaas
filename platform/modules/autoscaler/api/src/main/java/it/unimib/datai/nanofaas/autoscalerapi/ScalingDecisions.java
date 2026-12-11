package it.unimib.datai.nanofaas.autoscalerapi;

import java.util.Optional;

/** Read-only view of the latest decision for each active function. */
public interface ScalingDecisions {
    Optional<ScalingDecision> latest(String functionName);
}
