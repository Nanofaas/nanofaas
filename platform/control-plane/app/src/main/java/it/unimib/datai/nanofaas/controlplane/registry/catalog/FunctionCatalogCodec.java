package it.unimib.datai.nanofaas.controlplane.registry.catalog;

import it.unimib.datai.nanofaas.controlplaneapi.registry.RegisteredFunction;
import jakarta.validation.Validator;
import tools.jackson.databind.ObjectMapper;

import java.util.Collection;
import java.util.List;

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
        return FunctionCatalogRecords.validateAndSort(functions, spec -> validator.validate(spec).isEmpty());
    }

}
