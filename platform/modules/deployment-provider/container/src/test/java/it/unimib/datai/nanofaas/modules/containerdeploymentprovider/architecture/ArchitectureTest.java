package it.unimib.datai.nanofaas.modules.containerdeploymentprovider.architecture;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAPackage;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

@AnalyzeClasses(packages = "it.unimib.datai.nanofaas.modules.containerdeploymentprovider..",
        importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {

    // R5': SPI isolation. A cross-module extension is an explicit decision: add one
    // not(resideInAPackage(...)) line with a comment for every sanctioned pair
    // (ArchUnit 1.4 removed ignoreDependency from the base fluent API).
    @ArchTest
    static final ArchRule does_not_depend_on_other_modules =
            noClasses()
                    .that().resideInAPackage("..modules.containerdeploymentprovider..")
                    .should().dependOnClassesThat(
                            resideInAPackage("..modules..")
                                    .and(DescribedPredicate.not(resideInAPackage("..modules.containerdeploymentprovider.."))))
                    .as("module must not depend on other modules (SPI isolation)");

    /**
     * P22: the module consumes contracts, never the core implementations behind them.
     *
     * <p>The build graph already makes this impossible — this module's compile classpath holds the
     * contract libraries and not {@code :control-plane} — so the rule is a second line of defence
     * that names what must stay out if that dependency is ever added back. It is expressed by
     * package: the contracts live in their owners' namespaces ({@code controlplaneapi},
     * {@code executionruntimeapi}, {@code offloadapi}, {@code syncqueueapi}, ...), so everything
     * left under {@code controlplane..} and {@code execution..} is a core or engine implementation.</p>
     */
    @ArchTest
    static final ArchRule does_not_depend_on_core_implementations =
            noClasses()
                    .should().dependOnClassesThat()
                    .resideInAnyPackage("it.unimib.datai.nanofaas.controlplane..", "it.unimib.datai.nanofaas.execution..",
                            "it.unimib.datai.nanofaas.scheduler..")
                    .as("a module consumes contracts and ports, never core implementations");
}
