package it.unimib.datai.nanofaas.sdk.runtime;

import it.unimib.datai.nanofaas.common.model.InvocationRequest;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ProtocolClasspathTest {
    @Test
    void dispatcherAndSdkShareOneInvocationApi() {
        Class<?> type = InvocationRequest.class;
        String resource = type.getName().replace('.', '/') + ".class";
        var matches = type.getClassLoader().resources(resource).toList();
        assertEquals(1, matches.size(), () -> "Invocation API locations: " + matches);
    }
}
