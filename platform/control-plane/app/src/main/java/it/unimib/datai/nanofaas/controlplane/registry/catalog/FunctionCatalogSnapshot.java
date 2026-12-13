package it.unimib.datai.nanofaas.controlplane.registry.catalog;

import it.unimib.datai.nanofaas.controlplaneapi.registry.RegisteredFunction;

import java.util.List;

record FunctionCatalogSnapshot(int schemaVersion, List<RegisteredFunction> functions) {
    FunctionCatalogSnapshot {
        functions = List.copyOf(functions);
    }
}
