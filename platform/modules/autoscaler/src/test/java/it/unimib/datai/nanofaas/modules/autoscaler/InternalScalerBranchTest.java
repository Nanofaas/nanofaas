package it.unimib.datai.nanofaas.modules.autoscaler;

import it.unimib.datai.nanofaas.autoscalerapi.ScalingDecision;
import it.unimib.datai.nanofaas.executionruntimeapi.FunctionGeneration;

import it.unimib.datai.nanofaas.common.model.ExecutionMode;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.common.model.RuntimeMode;
import it.unimib.datai.nanofaas.common.model.ScalingConfig;
import it.unimib.datai.nanofaas.common.model.ScalingMetric;
import it.unimib.datai.nanofaas.common.model.ScalingStrategy;
import it.unimib.datai.nanofaas.controlplane.registry.ManagedDeploymentCoordinator;
import it.unimib.datai.nanofaas.controlplaneapi.deployment.ManagedDeploymentTarget;
import it.unimib.datai.nanofaas.controlplaneapi.deployment.ReplicaObservation;
import it.unimib.datai.nanofaas.deploymentproviderapi.ReplicaStatus;
import it.unimib.datai.nanofaas.controlplaneapi.registry.DeploymentMetadata;
import it.unimib.datai.nanofaas.controlplaneapi.registry.FunctionCatalogView;
import it.unimib.datai.nanofaas.controlplaneapi.registry.RegisteredFunction;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class InternalScalerBranchTest {

    @Mock
    private FunctionCatalogView registry;

    @Mock
    private ScalingMetricsReader metricsReader;

    @Mock
    private ManagedDeploymentCoordinator deploymentCoordinator;

    private InternalScaler scaler;
    private final WakeUpTestResources wakeUpResources = new WakeUpTestResources();

    @BeforeEach
    void setUp() {
        scaler = new InternalScaler(
                registry,
                metricsReader,
                deploymentCoordinator,
                new ScalingProperties(5000L, 0, 10),
                new ColdStartTracker(),
                wakeUpResources.coordinator()
        );
        lenient().when(deploymentCoordinator.generationOf(any())).thenAnswer(invocation ->
                wakeUpResources.generation(invocation.getArgument(0, RegisteredFunction.class).name()));
        lenient().when(deploymentCoordinator.setReplicas(any(FunctionGeneration.class), any(), anyInt())).thenReturn(true);
    }

    @AfterEach
    void closeWakeUpResources() {
        wakeUpResources.close();
    }

    @Test
    void scalingLoop_registryFailure_isHandledWithoutThrowing() {
        when(registry.listRegistered()).thenThrow(new RuntimeException("registry down"));

        assertThatCode(() -> scaler.scalingLoop()).doesNotThrowAnyException();
    }

    @Test
    void scalingLoop_functionFailure_doesNotBlockOtherFunctions() {
        RegisteredFunction bad = spec("bad", 1, 10, List.of(new ScalingMetric("queue_depth", "5", null)));
        RegisteredFunction good = spec("good", 1, 10, List.of(new ScalingMetric("queue_depth", "5", null)));

        when(registry.listRegistered()).thenReturn(List.of(bad, good));
        when(deploymentCoordinator.observeReplicaStatus(target(bad))).thenReturn(observed(1, 1));
        when(deploymentCoordinator.observeReplicaStatus(target(good))).thenReturn(observed(1, 1));
        when(metricsReader.readMetric(eq("bad"), any())).thenThrow(new RuntimeException("metric failure"));
        when(metricsReader.readMetric(eq("good"), any())).thenReturn(15.0);

        scaler.scalingLoop();

        verify(deploymentCoordinator).setReplicas(any(FunctionGeneration.class), eq(target(good)), eq(3));
    }

    @Test
    void scalingLoop_scaleUpCooldown_preventsSecondScaleUp() {
        RegisteredFunction spec = spec("echo", 1, 10, List.of(new ScalingMetric("queue_depth", "5", null)));

        when(registry.listRegistered()).thenReturn(List.of(spec));
        when(deploymentCoordinator.observeReplicaStatus(target(spec))).thenReturn(observed(1, 1));
        when(metricsReader.readMetric(eq("echo"), any())).thenReturn(15.0);

        scaler.scalingLoop();
        scaler.scalingLoop();

        verify(deploymentCoordinator, times(1)).setReplicas(any(FunctionGeneration.class), eq(target(spec)), eq(3));
    }

    @Test
    void scalingLoop_scaleDownCooldown_preventsSecondScaleDown() {
        RegisteredFunction spec = spec("echo", 1, 10, List.of(new ScalingMetric("in_flight", "2", null)));

        when(registry.listRegistered()).thenReturn(List.of(spec));
        when(deploymentCoordinator.observeReplicaStatus(target(spec))).thenReturn(observed(3, 3));
        when(metricsReader.readMetric(eq("echo"), any())).thenReturn(0.0);

        scaler.scalingLoop();
        scaler.scalingLoop();

        verify(deploymentCoordinator, times(1)).setReplicas(any(FunctionGeneration.class), eq(target(spec)), eq(1));
    }

    @Test
    void scalingLoop_blankOrInvalidTarget_usesDefaultTarget() {
        RegisteredFunction blankTarget = spec("blank", 0, 10, List.of(new ScalingMetric("queue_depth", " ", null)));
        RegisteredFunction invalidTarget = spec("invalid", 0, 10, List.of(new ScalingMetric("queue_depth", "abc", null)));

        when(registry.listRegistered()).thenReturn(List.of(blankTarget, invalidTarget));
        when(deploymentCoordinator.observeReplicaStatus(target(blankTarget))).thenReturn(observed(1, 1));
        when(deploymentCoordinator.observeReplicaStatus(target(invalidTarget))).thenReturn(observed(1, 1));
        when(metricsReader.readMetric(eq("blank"), any())).thenReturn(10.0);   // 10/50 => 0.2 => no scale
        when(metricsReader.readMetric(eq("invalid"), any())).thenReturn(25.0); // 25/50 => 0.5 => no scale

        scaler.scalingLoop();

        verify(deploymentCoordinator, never()).setReplicas(any(FunctionGeneration.class), any(), anyInt());
    }

    @Test
    void scalingDecisionCalculator_usesMaxMetricRatioAndClampsReplicas() {
        ScalingConfig scaling = new ScalingConfig(
                ScalingStrategy.INTERNAL,
                1,
                5,
                List.of(
                        new ScalingMetric("queue_depth", "5", null),
                        new ScalingMetric("cpu", "10", null)
                )
        );
        RegisteredFunction registered = spec("echo", 1, 5, scaling.metrics());
        FunctionSpec spec = registered.spec();
        ScalingDecisionCalculator calculator = new ScalingDecisionCalculator(metricsReader);

        when(metricsReader.readMetric("echo", scaling.metrics().get(0))).thenReturn(15.0);
        when(metricsReader.readMetric("echo", scaling.metrics().get(1))).thenReturn(40.0);

        ScalingDecision decision = calculator.calculate(spec, 2);

        assertThat(decision.currentReplicas()).isEqualTo(2);
        assertThat(decision.desiredReplicas()).isEqualTo(5);
        assertThat(decision.maxRatio()).isEqualTo(4.0);
        assertThat(decision.downscaleSignal()).isFalse();
    }

    /** #321: reading rps consumes the dispatch sample, so two rps targets must share one observation. */
    @Test
    void calculator_readsEachMetricOncePerEvaluation() {
        for (List<String> targets : List.of(List.of("1e99", "1"), List.of("1", "1e99"))) {
            List<ScalingMetric> metrics = targets.stream().map(target -> new ScalingMetric("rps", target, null)).toList();
            FunctionSpec spec = spec("echo", 1, 10, metrics).spec();
            ScalingMetricsReader reader = mock(ScalingMetricsReader.class);
            // The first read sees the traffic; a second one finds the sample already advanced.
            when(reader.readMetric(eq("echo"), any())).thenReturn(1_000_000.0, 0.0);

            ScalingDecision decision = new ScalingDecisionCalculator(reader).calculate(spec, 1);

            assertThat(decision.desiredReplicas()).as("targets %s", targets).isEqualTo(10);
        }
    }

    @Test
    void cooldownTracker_blocksImmediateRepeatScaleUpUntilReset() {
        ScalingCooldownTracker tracker = new ScalingCooldownTracker();
        Instant now = Instant.parse("2026-03-06T10:00:00Z");

        assertThat(tracker.allowScaleUp("echo", now)).isTrue();
        tracker.recordScaleUp("echo", now);
        assertThat(tracker.allowScaleUp("echo", now.plusMillis(1_000))).isFalse();

        tracker.clear("echo");

        assertThat(tracker.allowScaleUp("echo", now.plusMillis(1_000))).isTrue();
    }

    private RegisteredFunction spec(String name, int minReplicas, int maxReplicas, List<ScalingMetric> metrics) {
        return new RegisteredFunction(new FunctionSpec(
                name,
                "image:latest",
                List.of(),
                Map.of(),
                null,
                30000,
                4,
                100,
                3,
                "http://fn-" + name + ".default.svc:8080/invoke",
                ExecutionMode.DEPLOYMENT,
                RuntimeMode.HTTP,
                null,
                new ScalingConfig(ScalingStrategy.INTERNAL, minReplicas, maxReplicas, metrics)
        ), new DeploymentMetadata(ExecutionMode.DEPLOYMENT, ExecutionMode.DEPLOYMENT, "k8s", null));
    }
    private static ManagedDeploymentTarget target(RegisteredFunction function) {
        return new ManagedDeploymentTarget(function.name(), function.deploymentMetadata().deploymentBackend());
    }
    /** A fresh observation carrying the replica counts the periodic path would read. */
    private static ReplicaObservation observed(int desiredReplicas, int readyReplicas) {
        return ReplicaObservation.fresh(new ReplicaStatus(desiredReplicas, readyReplicas), Instant.EPOCH);
    }
}
