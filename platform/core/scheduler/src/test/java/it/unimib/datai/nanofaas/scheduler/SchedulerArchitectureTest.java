package it.unimib.datai.nanofaas.scheduler;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.importer.ClassFileImporter;
import it.unimib.datai.nanofaas.execution.AttemptCoordinator;
import org.junit.jupiter.api.Test;

class SchedulerArchitectureTest {
    @Test
    void schedulerOwnsPendingWorkAndHasNoRuntimeImplementation() {
        var origin = SchedulerEngine.class.getProtectionDomain().getCodeSource().getLocation();
        var engine = new ClassFileImporter().importUrl(origin);
        assertThat(engine.contain(SchedulerEngine.class.getName())).isTrue();
        assertThat(engine.contain(PendingWorkStore.class.getName())).isTrue();
        assertThat(SchedulerEngine.class.getPackageName()).isEqualTo("it.unimib.datai.nanofaas.scheduler");
        assertThat(engine.contain(AttemptCoordinator.class.getName())).isFalse();
        assertThat(engine).allMatch(c -> c.getPackageName().equals("it.unimib.datai.nanofaas.scheduler"));
        var runtime = new ClassFileImporter().importUrl(
                AttemptCoordinator.class.getProtectionDomain().getCodeSource().getLocation());
        assertThat(runtime.contain(AttemptCoordinator.class.getName())).isTrue();
        assertThat(runtime).noneMatch(c -> c.getPackageName().equals("it.unimib.datai.nanofaas.scheduler"));

        classes().should().onlyDependOnClassesThat().resideInAnyPackage(
                "it.unimib.datai.nanofaas.scheduler..",
                "it.unimib.datai.nanofaas.executionruntimeapi..",
                "java..", "org.slf4j..")
                .check(engine);
    }
}
