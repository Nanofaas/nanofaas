package it.unimib.datai.nanofaas.deploymentproviderapi;

import it.unimib.datai.nanofaas.common.model.FunctionSpec;

@FunctionalInterface
public interface ImageValidator {
    void validate(FunctionSpec spec);
}
