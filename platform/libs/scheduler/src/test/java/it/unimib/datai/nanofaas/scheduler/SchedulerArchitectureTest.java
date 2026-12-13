package it.unimib.datai.nanofaas.scheduler;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import it.unimib.datai.nanofaas.execution.AttemptCoordinator;
import it.unimib.datai.nanofaas.executionruntimeapi.InvocationTask;
import it.unimib.datai.nanofaas.executionruntimeapi.SchedulerControl;
import it.unimib.datai.nanofaas.executionruntimeapi.SchedulerSelection;
import it.unimib.datai.nanofaas.executionruntimeapi.SchedulingIndex;
import it.unimib.datai.nanofaas.executionruntimeapi.SchedulingStrategy;
import it.unimib.datai.nanofaas.executionruntimeapi.SchedulingTicket;
import org.junit.jupiter.api.Test;

import java.util.Set;

class SchedulerArchitectureTest {
    @Test
    void schedulerOwnsPendingWorkAndHasNoRuntimeImplementation() {
        var engine = artifactOf(SchedulerEngine.class);
        assertThat(engine.contain(SchedulerEngine.class.getName())).isTrue();
        assertThat(engine.contain(PendingWorkStore.class.getName())).isTrue();
        assertThat(SchedulerEngine.class.getPackageName()).isEqualTo("it.unimib.datai.nanofaas.scheduler");
        assertThat(engine.contain(AttemptCoordinator.class.getName())).isFalse();
        assertThat(engine).allMatch(c -> c.getPackageName().equals("it.unimib.datai.nanofaas.scheduler"));
        var runtime = artifactOf(AttemptCoordinator.class);
        assertThat(runtime.contain(AttemptCoordinator.class.getName())).isTrue();
        assertThat(runtime).noneMatch(c -> c.getPackageName().equals("it.unimib.datai.nanofaas.scheduler"));

        classes().should().onlyDependOnClassesThat().resideInAnyPackage(
                "it.unimib.datai.nanofaas.scheduler..",
                "it.unimib.datai.nanofaas.executionruntimeapi..",
                "java..", "org.slf4j..")
                .check(engine);

        noClasses().should().beAssignableTo(SchedulingStrategy.class).check(engine);
        noClasses().should().beAssignableTo(SchedulingIndex.class).check(engine);
    }

    @Test
    void schedulerContractsHaveTheirOwnArtifactAndExecutionHasNoDependencyOnThem() {
        Set<String> contracts = Set.of(SchedulerControl.class.getName(), SchedulerSelection.class.getName(),
                SchedulingIndex.class.getName(), SchedulingStrategy.class.getName(), SchedulingTicket.class.getName());
        var schedulerApi = artifactOf(SchedulingStrategy.class);
        assertThat(schedulerApi).extracting(JavaClass::getName).containsExactlyInAnyOrderElementsOf(contracts);

        var executionApi = artifactOf(InvocationTask.class);
        assertThat(executionApi).extracting(JavaClass::getName).doesNotContainAnyElementsOf(contracts);
        classes().should().onlyDependOnClassesThat().resideInAnyPackage(
                "it.unimib.datai.nanofaas.executionruntimeapi..", "java..").check(schedulerApi);

        var schedulerType = new DescribedPredicate<JavaClass>("a scheduler contract or implementation") {
            @Override
            public boolean test(JavaClass type) {
                var target = type.getBaseComponentType();
                return contracts.contains(target.getName())
                        || target.getPackageName().equals(SchedulerEngine.class.getPackageName());
            }
        };
        noClasses().should().dependOnClassesThat(schedulerType).check(executionApi);
        noClasses().should().dependOnClassesThat(schedulerType).check(artifactOf(AttemptCoordinator.class));
    }

    private static JavaClasses artifactOf(Class<?> type) {
        return new ClassFileImporter().importUrl(type.getProtectionDomain().getCodeSource().getLocation());
    }
}
