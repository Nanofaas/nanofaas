package it.unimib.datai.nanofaas.modules.p2pdiscovery;

import com.tngtech.archunit.core.importer.ClassFileImporter;
import io.scalecube.cluster.transport.api.MessageCodec;
import it.unimib.datai.nanofaas.modules.p2pdiscovery.wire.fixture.ForbiddenWireDependency;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Modifier;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

class PeerWireBoundaryTest {
    private static final String WIRE_PACKAGE = "it.unimib.datai.nanofaas.modules.p2pdiscovery.wire";
    private static final String FACADE = WIRE_PACKAGE + ".ScaleCubeWireCodec";

    @Test
    void wireFactoryExposesOnlyTheUpstreamCodecContract() throws ReflectiveOperationException {
        var facade = Class.forName(FACADE);
        var factory = facade.getDeclaredMethod("create");
        assertThat(factory.getReturnType()).isEqualTo(MessageCodec.class);
        assertThat(facade.getConstructors()).isEmpty();
        var codec = (MessageCodec) factory.invoke(null);
        assertThat(codec.getClass().getPackageName()).isEqualTo(WIRE_PACKAGE);
        assertThat(Modifier.isPublic(codec.getClass().getModifiers())).isFalse();
    }

    @Test
    void wireDependencyOnProductPeerApiIsRejected() {
        var fixture = new ClassFileImporter().importClasses(ForbiddenWireDependency.class);
        assertThat(wireIsolation().evaluate(fixture).hasViolation()).isTrue();
    }

    @Test
    void wireImplementationHasNoProductDependencies() throws ClassNotFoundException {
        var production = new ClassFileImporter().importClasses(
                Class.forName(FACADE), Class.forName(WIRE_PACKAGE + ".PeerClusterCodec"));
        wireIsolation().check(production);
    }

    private static com.tngtech.archunit.lang.ArchRule wireIsolation() {
        return noClasses().that().resideInAPackage(WIRE_PACKAGE + "..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "it.unimib.datai.nanofaas.modules.p2pdiscovery", "..nanofaas.p2papi..",
                        "..nanofaas.controlplane..", "..nanofaas.modules.offload..");
    }
}
