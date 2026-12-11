package it.unimib.datai.nanofaas.controlplane.capacity;

import it.unimib.datai.nanofaas.executionruntimeapi.FunctionGeneration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

class InvocationCapacityConfigurationTest {
    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withBean(FunctionCapacityRegistry.class)
            .withUserConfiguration(InvocationCapacityConfiguration.class);

    @Test
    void invalidBoundPropertiesAbortContextStartup() {
        contextRunner
                .withPropertyValues(
                        "nanofaas.invocation-capacity.executions-global=1",
                        "nanofaas.invocation-capacity.executions-per-function=2")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasRootCauseMessage(
                                    "executions-per-function must not exceed executions-global");
                });
    }

    @Test
    void configuredExecutionCanonicalAndWaiterOwnersAllDrainToZero() {
        contextRunner.run(context -> {
            assertThat(context).hasNotFailed();
            FunctionCapacityRegistry generations = context.getBean(FunctionCapacityRegistry.class);
            generations.register("fn", 1);
            FunctionGeneration generation = generations.activeGeneration("fn");
            InvocationCapacity invocations = context.getBean(InvocationCapacity.class);
            WaiterCapacity waiters = context.getBean(WaiterCapacity.class);

            InvocationCapacity.Admission admission = invocations.reserve("fn", 128);
            admission.publish();
            WaiterCapacity.Waiter waiter = waiters.reserve(generation);

            waiter.close();
            admission.logicalExecution().close();
            admission.canonicalInput().close();

            assertThat(invocations.executionReservedGlobally()).isZero();
            assertThat(invocations.inputReservedGlobally()).isZero();
            assertThat(waiters.reservedGlobally()).isZero();
        });
    }
}
