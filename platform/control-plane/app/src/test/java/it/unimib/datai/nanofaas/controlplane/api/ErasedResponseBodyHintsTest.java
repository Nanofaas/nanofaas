package it.unimib.datai.nanofaas.controlplane.api;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.annotation.ReflectiveRuntimeHintsRegistrar;
import org.springframework.aot.hint.predicate.RuntimeHintsPredicates;

import java.lang.reflect.RecordComponent;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * These records leave the controllers through ResponseEntity&lt;Object&gt;, so AOT cannot infer
 * them from any signature. A native image then refuses to serialize them — GET
 * /v1/functions/{name}/replicas answered 500 with "Record components not available" — while the
 * JVM, which needs no metadata, serves them fine. Jackson reads a record through its component
 * accessors, so every accessor must be invocable.
 */
class ErasedResponseBodyHintsTest {

    static Stream<String> erasedBodies() {
        var core = Stream.of("FunctionResponse", "InvocationController$InvocationQuotaError");
        return Boolean.getBoolean("nanofaas.withManagedProvider")
                ? Stream.concat(core, Stream.of("ReplicaResponse", "ReplicaStatusResponse"))
                : core;
    }

    @ParameterizedTest
    @MethodSource("erasedBodies")
    void everyRecordAccessorOfAnErasedBodyIsInvocableInANativeImage(String typeName) throws Exception {
        RuntimeHints hints = new RuntimeHints();
        var registrar = new ReflectiveRuntimeHintsRegistrar();
        registrar.registerRuntimeHints(hints, FunctionController.class, InvocationController.class);
        String api = FunctionController.class.getPackageName() + ".";
        if (Boolean.getBoolean("nanofaas.withManagedProvider")) {
            registrar.registerRuntimeHints(hints, Class.forName(api + "ReplicaController"));
        }
        RecordComponent[] components = Class.forName(api + typeName).getRecordComponents();

        assertThat(components).isNotEmpty();
        for (RecordComponent component : components) {
            assertThat(RuntimeHintsPredicates.reflection().onMethodInvocation(component.getAccessor()))
                    .as("%s.%s()", typeName, component.getName())
                    .accepts(hints);
        }
    }
}
