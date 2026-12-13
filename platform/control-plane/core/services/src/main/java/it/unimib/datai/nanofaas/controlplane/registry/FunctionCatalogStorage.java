package it.unimib.datai.nanofaas.controlplane.registry;

import it.unimib.datai.nanofaas.controlplaneapi.registry.RegisteredFunction;

import java.util.Collection;

/** Storage for complete catalog snapshots. A successful save commits the replacement. */
public interface FunctionCatalogStorage {
    Collection<RegisteredFunction> load();

    void save(Collection<RegisteredFunction> functions);
}
