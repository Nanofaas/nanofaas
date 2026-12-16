package it.unimib.datai.nanofaas.controlplane.architecture;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import it.unimib.datai.nanofaas.controlplaneapi.deployment.ReplicaObservation;
import it.unimib.datai.nanofaas.controlplaneapi.registry.FunctionCatalogView;
import it.unimib.datai.nanofaas.deploymentproviderapi.ManagedDeploymentProvider;
import it.unimib.datai.nanofaas.executionruntimeapi.InvocationTask;
import it.unimib.datai.nanofaas.executionruntimeapi.SchedulingStrategy;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Modifier;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.jar.JarFile;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

class ModuleContractPurityTest {
    private static final String ROOT = "it.unimib.datai.nanofaas.";

    @Test
    void contractArtifactsContainOnlyContractTypesAndAllowedDependencies() throws IOException, ClassNotFoundException {
        var projects = Set.copyOf(Arrays.asList(System.getProperty("nanofaas.contractProjects").split(",")));
        check(FunctionCatalogView.class, "controlplaneapi", ROOT + "common", ROOT + "deploymentproviderapi",
                ROOT + "executionruntimeapi", "org.slf4j", "org.reactivestreams");
        check(InvocationTask.class, "executionruntimeapi", ROOT + "common");
        check(SchedulingStrategy.class, "executionruntimeapi", ROOT + "executionruntimeapi");
        check(ManagedDeploymentProvider.class, "deploymentproviderapi", ROOT + "common");
        if (projects.contains("offload-api")) {
            check(Class.forName(ROOT + "offloadapi.OffloadGateway"), "offloadapi", ROOT + "common",
                    ROOT + "executionruntimeapi", ROOT + "controlplaneapi", "reactor.core", "org.reactivestreams");
        }
        // A direct build can include the Gradle project while deliberately omitting
        // the sync contract from the server and test classpaths.
        if (Arrays.asList(System.getProperty("nanofaas.selectedControlPlaneModules", "").split(","))
                .contains("sync-queue")) {
            check(Class.forName(ROOT + "syncqueueapi.SyncAdmissionPolicy"), "syncqueueapi", ROOT + "controlplaneapi");
        }
        if (projects.contains("runtime-config-api")) {
            check(Class.forName(ROOT + "runtimeconfigapi.RuntimeConfigExtension"), "runtimeconfigapi");
        }
        if (projects.contains("p2p-api")) {
            check(Class.forName(ROOT + "p2papi.PeerEndpoint"), "p2papi", "reactor.core");
        }
        if (projects.contains("forecasting-api")) {
            check(Class.forName(ROOT + "forecastingapi.HoltForecastAlgorithm"), "forecastingapi");
        }
        if (projects.contains("autoscaler-api")) {
            check(Class.forName(ROOT + "autoscalerapi.ScalingDecision"), "autoscalerapi");
        }
        if (projects.contains("build-metadata-api")) {
            check(Class.forName(ROOT + "buildmetadataapi.BuildMetadata"), "buildmetadataapi");
        }
        if (projects.contains("concurrency-control-api")) {
            check(Class.forName(ROOT + "concurrencycontrolapi.ConcurrencyTargets"), "concurrencycontrolapi");
        }
        if (projects.contains("async-queue-api")) {
            checkReservedApi("async-queue-api", "asyncqueueapi");
        }
        if (projects.contains("forecasting-wasm-api")) {
            checkReservedApi("forecasting-wasm-api", "forecastingwasmapi");
        }
    }

    private static void checkReservedApi(String project, String namespace) throws IOException {
        Path jar = Path.of(System.getProperty("nanofaas." + project + ".jar"));
        assertThat(jar).isRegularFile();
        try (JarFile artifact = new JarFile(jar.toFile())) {
            checkTypes(new ClassFileImporter().importJar(artifact), namespace);
        }
    }

    private static void check(Class<?> marker, String namespace, String... allowedPackages) {
        var subjects = new ClassFileImporter().importUrl(marker.getProtectionDomain().getCodeSource().getLocation());
        assertThat(subjects.contain(marker.getName())).as("artifact contains %s", marker.getName()).isTrue();
        checkTypes(subjects, namespace, allowedPackages);
    }

    private static void checkTypes(JavaClasses subjects, String namespace, String... allowedPackages) {
        Set<String> ownTypes = subjects.stream().map(JavaClass::getName).collect(Collectors.toSet());
        var violations = new ArrayList<String>();
        for (JavaClass subject : subjects) {
            assertThat(inPackage(subject.getPackageName(), ROOT + namespace)).as(subject.getName()).isTrue();
            violations.addAll(violations(subject, ownTypes, List.of(allowedPackages)));
        }
        assertThat(violations).isEmpty();
    }

    private static List<String> violations(JavaClass subject, Set<String> ownTypes, List<String> allowedPackages) {
        var violations = new ArrayList<String>();
        Class<?> type = subject.reflect();
        if (!(type.isInterface() || type.isRecord() || type.isEnum() || Throwable.class.isAssignableFrom(type))) {
            violations.add(type.getName() + " is a concrete implementation");
        }
        if (type.isInterface() && !(type.equals(ReplicaObservation.class) && type.isSealed())) {
            for (var method : type.getDeclaredMethods()) {
                if (Modifier.isStatic(method.getModifiers()) && !Modifier.isPrivate(method.getModifiers())
                        && !method.isSynthetic()) {
                    violations.add(type.getName() + " declares static API method " + method.getName());
                }
            }
        }
        for (var dependency : subject.getDirectDependenciesFromSelf()) {
            JavaClass target = dependency.getTargetClass().getBaseComponentType();
            String pkg = target.getPackageName();
            if (!(target.isPrimitive() || ownTypes.contains(target.getName())
                    || inPackage(pkg, "java") || inPackage(pkg, "javax")
                    || allowedPackages.stream().anyMatch(allowed -> inPackage(pkg, allowed)))) {
                violations.add(dependency.getDescription());
            }
        }
        return violations;
    }

    private static boolean inPackage(String name, String parent) {
        return name.equals(parent) || name.startsWith(parent + ".");
    }

    static final class ConcreteFixture {}
    interface FactoryFixture {
        static void unexpectedFactory() {}
    }
    interface ForeignDependencyFixture {
        ConcreteFixture foreign();
    }

    @Test
    void rejectsImplementationsFactoriesAndForeignTypes() {
        var fixture = new ClassFileImporter().importClasses(
                ConcreteFixture.class, FactoryFixture.class, ForeignDependencyFixture.class);
        assertThat(violations(fixture.get(ConcreteFixture.class), Set.of(), List.of()))
                .anyMatch(text -> text.contains("concrete implementation"));
        assertThat(violations(fixture.get(FactoryFixture.class), Set.of(), List.of()))
                .anyMatch(text -> text.contains("unexpectedFactory"));
        assertThat(violations(fixture.get(ForeignDependencyFixture.class), Set.of(), List.of()))
                .anyMatch(text -> text.contains("ConcreteFixture"));
    }
}
