package it.unimib.datai.nanofaas.containerdeployment;

import java.time.Duration;

public record LocalDeploymentSettings(Duration readinessTimeout, Duration readinessPollInterval) {
}
