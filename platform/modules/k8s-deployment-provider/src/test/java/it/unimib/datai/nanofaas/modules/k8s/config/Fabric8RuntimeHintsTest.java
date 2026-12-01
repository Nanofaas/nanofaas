package it.unimib.datai.nanofaas.modules.k8s.config;

import io.fabric8.kubernetes.api.model.DeleteOptions;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.PodFluent;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import io.fabric8.kubernetes.client.impl.KubernetesClientImpl;
import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.MemberCategory;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.predicate.RuntimeHintsPredicates;

import java.io.IOException;
import java.net.URL;
import java.util.Enumeration;

import static org.assertj.core.api.Assertions.assertThat;

class Fabric8RuntimeHintsTest {

    /** The provider's informer reads EndpointSlices reflectively in the native image. */
    @Test
    void registerHints_registersEndpointSliceTypes() {
        RuntimeHints hints = new RuntimeHints();

        new Fabric8RuntimeHints.Fabric8Hints().registerHints(hints, getClass().getClassLoader());

        assertThat(RuntimeHintsPredicates.reflection()
                .onType(io.fabric8.kubernetes.api.model.discovery.v1.EndpointSlice.class).test(hints)).isTrue();
        assertThat(RuntimeHintsPredicates.reflection()
                .onType(io.fabric8.kubernetes.api.model.discovery.v1.EndpointSliceList.class).test(hints)).isTrue();
    }

    /**
     * Jackson reads and writes the model classes, never their generated builders and fluents, which
     * are three quarters of the model packages' classes and most of their public methods.
     */
    @Test
    void registerHints_leavesOutTheModelBuildersAndFluents() {
        RuntimeHints hints = new RuntimeHints();

        new Fabric8RuntimeHints.Fabric8Hints().registerHints(hints, getClass().getClassLoader());

        assertThat(RuntimeHintsPredicates.reflection().onType(PodBuilder.class).test(hints)).isFalse();
        assertThat(RuntimeHintsPredicates.reflection().onType(PodFluent.class).test(hints)).isFalse();
        assertThat(RuntimeHintsPredicates.reflection().onType(PodFluent.SpecNested.class).test(hints)).isFalse();
        assertThat(RuntimeHintsPredicates.reflection().onType(DeploymentBuilder.class).test(hints)).isFalse();
        assertThat(RuntimeHintsPredicates.reflection().onType(Deployment.class).test(hints)).isTrue();
    }

    @Test
    void registerHints_registersCoreFabric8Types() {
        RuntimeHints hints = new RuntimeHints();
        ClassLoader classLoader = getClass().getClassLoader();

        new Fabric8RuntimeHints.Fabric8Hints().registerHints(hints, classLoader);

        assertThat(RuntimeHintsPredicates.reflection()
                .onType(Pod.class)
                .withMemberCategory(MemberCategory.INVOKE_PUBLIC_METHODS)
                .test(hints)).isTrue();
        assertThat(RuntimeHintsPredicates.reflection()
                .onType(DeleteOptions.class)
                .withMemberCategory(MemberCategory.INVOKE_PUBLIC_METHODS)
                .test(hints)).isTrue();
        assertThat(RuntimeHintsPredicates.reflection()
                .onType(KubernetesClientImpl.class)
                .withMemberCategory(MemberCategory.INVOKE_DECLARED_CONSTRUCTORS)
                .test(hints)).isTrue();
        assertThat(hints.reflection().typeHints().count()).isGreaterThan(2);
    }

    @Test
    void registerHints_whenClassloaderEnumerationFails_keepsBaseHints() {
        RuntimeHints hints = new RuntimeHints();
        ClassLoader failingLoader = new ClassLoader(getClass().getClassLoader()) {
            @Override
            public Enumeration<URL> getResources(String name) throws IOException {
                throw new IOException("simulated");
            }
        };

        new Fabric8RuntimeHints.Fabric8Hints().registerHints(hints, failingLoader);

        assertThat(RuntimeHintsPredicates.reflection()
                .onType(Pod.class)
                .withMemberCategory(MemberCategory.INVOKE_PUBLIC_METHODS)
                .test(hints)).isTrue();
        assertThat(RuntimeHintsPredicates.reflection()
                .onType(DeleteOptions.class)
                .withMemberCategory(MemberCategory.INVOKE_PUBLIC_METHODS)
                .test(hints)).isTrue();
    }
}
