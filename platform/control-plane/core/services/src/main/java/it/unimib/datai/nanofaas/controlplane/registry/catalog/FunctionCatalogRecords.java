package it.unimib.datai.nanofaas.controlplane.registry.catalog;

import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.controlplaneapi.registry.RegisteredFunction;

import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.function.Predicate;

/** Validates the records in a catalog snapshot and orders them by function name. */
public final class FunctionCatalogRecords {
    private FunctionCatalogRecords() {
    }

    public static List<RegisteredFunction> validateAndSort(Collection<RegisteredFunction> functions,
                                                           Predicate<FunctionSpec> validSpec) {
        try {
            List<RegisteredFunction> sorted = functions.stream()
                    .sorted(Comparator.comparing(RegisteredFunction::name)).toList();
            if (sorted.stream().map(RegisteredFunction::name).distinct().count() != sorted.size()) {
                throw new IllegalStateException("Function catalog contains duplicate names");
            }
            for (RegisteredFunction function : sorted) {
                if (!validSpec.test(function.spec())) {
                    throw new IllegalStateException("Function catalog contains an invalid function: " + function.name());
                }
            }
            return sorted;
        } catch (IllegalStateException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            throw new IllegalStateException("Function catalog contains an invalid function", exception);
        }
    }
}
