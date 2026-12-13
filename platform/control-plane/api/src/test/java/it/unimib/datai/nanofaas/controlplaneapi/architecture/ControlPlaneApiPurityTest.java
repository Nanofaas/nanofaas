package it.unimib.datai.nanofaas.controlplaneapi.architecture;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import it.unimib.datai.nanofaas.controlplaneapi.registry.FunctionCatalogView;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@code :control-plane-api} artifact holds the core's contracts, and nothing a contract
 * cannot legally name.
 *
 * <p>The primary guard is the build graph: this project's production classpath is
 * {@code :common} (with jakarta.validation-api and jackson-annotations behind it),
 * {@code :execution-runtime-api}, {@code :deployment-provider-api} , slf4j and Reactive Streams, and nothing else,
 * so a reference to a core implementation or to the offload and sync-queue contracts does not
 * compile. These rules exist for the case the build file changes: an added dependency would
 * silently widen what the artifact may reference, and the whitelist notices it. The subjects
 * are selected by origin (the artifact's own code source, anchored on
 * {@link FunctionCatalogView}), not by package name.</p>
 */
class ControlPlaneApiPurityTest {

    private final JavaClasses apiClasses = new ClassFileImporter()
            .importUrl(FunctionCatalogView.class.getProtectionDomain().getCodeSource().getLocation());

    @Test
    void theApiReferencesOnlyItsOwnTypesTheWireModelsTheAllowedContractsAndSlf4j() {
        purityRule().check(apiClasses);
    }

    private com.tngtech.archunit.lang.ArchRule purityRule() {
        assertTrue(apiClasses.contain(FunctionCatalogView.class.getName()), "control-plane-api artifact must have subjects");
        var ownTypes = new DescribedPredicate<JavaClass>("belong to the control-plane-api artifact") {
            @Override
            public boolean test(JavaClass type) {
                return apiClasses.contain(type.getBaseComponentType().getName());
            }
        };
        return classes().should().onlyDependOnClassesThat(ownTypes.or(
                JavaClass.Predicates.resideInAnyPackage(
                        "it.unimib.datai.nanofaas.common..",
                        "it.unimib.datai.nanofaas.executionruntimeapi..",
                        "it.unimib.datai.nanofaas.deploymentproviderapi..",
                        "java..", "javax..", "org.slf4j..", "org.reactivestreams..")))
                .as("control-plane-api depends only on its own artifact, common, execution-runtime-api, "
                        + "deployment-provider-api , slf4j and Reactive Streams");
    }

    static final class ForeignImplementation { }
    static final class ApiConsumerFixture { ForeignImplementation implementation; }

    @Test
    void rejectsForeignTypesInTheContractNamespace() {
        var result = purityRule().evaluate(new ClassFileImporter().importClasses(ApiConsumerFixture.class));
        assertTrue(result.hasViolation());
        assertTrue(result.getFailureReport().getDetails().toString().contains("ForeignImplementation"));
    }

    @Test
    void theApiCarriesNoFrameworkOrInfrastructureDependency() {
        noClasses().should().dependOnClassesThat()
                .resideInAnyPackage(
                        "org.springframework..",
                        "reactor..",
                        "com.github.benmanes..",
                        "io.micrometer..",
                        "tools.jackson..",
                        "com.fasterxml.jackson..",
                        "io.fabric8..",
                        "com.github.dockerjava..")
                .as("control-plane-api holds no Spring, Reactor, autoconfiguration, cache, metrics, JSON or provider client")
                .check(apiClasses);
    }

    @Test
    void theApiNeverDependsOnAnImplementationOrAModuleOwnedContract() {
        // No enumeration of module packages: the whole module namespace is off limits, which also
        // holds for a module added later. The core's implementation namespace (controlplane..)
        // is distinct from this artifact's (controlplaneapi..), and the offload and sync-queue
        // contracts belong to their modules, which depend on execution-runtime-api, not on this.
        noClasses().should().dependOnClassesThat()
                .resideInAnyPackage(
                        "it.unimib.datai.nanofaas.modules..",
                        "it.unimib.datai.nanofaas.controlplane..",
                        "it.unimib.datai.nanofaas.execution..",
                        "it.unimib.datai.nanofaas.scheduler..",
                        "it.unimib.datai.nanofaas.offloadapi..",
                        "it.unimib.datai.nanofaas.syncqueueapi..")
                .as("a core contract never points at an implementation or at a module-owned contract")
                .check(apiClasses);
    }
}
