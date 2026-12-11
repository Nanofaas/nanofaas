package it.unimib.datai.nanofaas.controlplane.deployment;

import it.unimib.datai.nanofaas.controlplaneapi.deployment.DeploymentWakeUpControl;
import it.unimib.datai.nanofaas.controlplaneapi.deployment.ManagedDeploymentTarget;
import it.unimib.datai.nanofaas.executionruntimeapi.FunctionGeneration;

import java.util.function.BooleanSupplier;

/**
 * The control for a control plane with no managed deployment provider: nothing ever wakes a
 * deployment, so nothing is protected and every scale-down runs.
 */
public enum UnprotectedDeploymentWakeUpControl implements DeploymentWakeUpControl {
    INSTANCE;

    @Override
    public boolean scaleDownIfUnprotected(FunctionGeneration generation, ManagedDeploymentTarget target,
                                          BooleanSupplier scaleDown) {
        return scaleDown.getAsBoolean();
    }

    @Override
    public boolean scaleToZeroIfUnprotected(FunctionGeneration generation, ManagedDeploymentTarget target,
                                            BooleanSupplier scaleDown) {
        return scaleDown.getAsBoolean();
    }

    @Override
    public void removeFunctionState(String functionName) {
        // No wake-up state is ever held.
    }
}
