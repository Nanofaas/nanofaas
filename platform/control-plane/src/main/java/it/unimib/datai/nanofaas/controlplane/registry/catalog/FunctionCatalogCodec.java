package it.unimib.datai.nanofaas.controlplane.registry.catalog;

import it.unimib.datai.nanofaas.controlplaneapi.registry.RegisteredFunction;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import tools.jackson.databind.ObjectMapper;

import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

/** JSON format of the durable function catalog. The caller owns persistence. */
public final class FunctionCatalogCodec {
    private static final int SCHEMA = 1;

    private final ObjectMapper objectMapper;
    private final Validator validator;

    public FunctionCatalogCodec(ObjectMapper objectMapper, Validator validator) {
        this.objectMapper = objectMapper;
        this.validator = validator;
    }

    public List<RegisteredFunction> decode(byte[] bytes) {
        FunctionCatalogSnapshot snapshot = objectMapper.readValue(bytes, FunctionCatalogSnapshot.class);
        if (snapshot.schemaVersion() != SCHEMA) {
            throw new IllegalStateException("Unsupported function catalog schema: " + snapshot.schemaVersion());
        }
        return validateAndSort(snapshot.functions());
    }

    public byte[] encodeValidated(List<RegisteredFunction> sorted) {
        return objectMapper.writeValueAsBytes(new FunctionCatalogSnapshot(SCHEMA, sorted));
    }

    public List<RegisteredFunction> validateAndSort(Collection<RegisteredFunction> functions) {
        try {
            List<RegisteredFunction> sorted = functions.stream().sorted(Comparator.comparing(RegisteredFunction::name)).toList();
            if (sorted.stream().map(RegisteredFunction::name).distinct().count() != sorted.size()) {
                throw new IllegalStateException("Function catalog contains duplicate names");
            }
            for (RegisteredFunction function : sorted) {
                Set<ConstraintViolation<Object>> violations = validator.validate(function.spec());
                if (!violations.isEmpty()) {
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
