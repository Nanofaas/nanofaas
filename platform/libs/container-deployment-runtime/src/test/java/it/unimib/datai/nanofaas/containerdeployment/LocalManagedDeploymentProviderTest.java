package it.unimib.datai.nanofaas.containerdeployment;

import it.unimib.datai.nanofaas.common.model.ExecutionMode;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.common.model.RuntimeMode;
import it.unimib.datai.nanofaas.common.model.ScalingConfig;
import it.unimib.datai.nanofaas.common.model.ScalingMetric;
import it.unimib.datai.nanofaas.common.model.ScalingStrategy;
import it.unimib.datai.nanofaas.controlplane.deployment.ProvisionResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LocalManagedDeploymentProviderTest {
    @Test
    void runFailureDoesNotRemoveForeignResource() {
        var adapter = mock(ContainerRuntimeAdapter.class);
        var proxy = mock(ManagedReplicaSet.class);
        when(adapter.runContainer(any())).thenThrow(new IllegalStateException("name occupied"));
        when(adapter.listManagedContainers("echo")).thenReturn(List.of());
        var provider = new LocalManagedDeploymentProvider("test-runtime",
                new LocalDeploymentSettings(null, Duration.ofSeconds(1), Duration.ofMillis(10)),
                adapter, mock(EndpointProbe.class), factoryReturning(proxy));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> provider.provision(spec()))
                .isInstanceOf(IllegalStateException.class);
        verify(adapter, org.mockito.Mockito.never()).removeContainer(anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://10.90.0.2:8080", "http://nanofaas-echo-r1:8080"})
    void provisionUsesTheEndpointReturnedByTheAdapter(String endpoint) {
        ContainerRuntimeAdapter adapter = mock(ContainerRuntimeAdapter.class);
        EndpointProbe probe = mock(EndpointProbe.class);
        ManagedReplicaSet proxy = mock(ManagedReplicaSet.class);
        when(adapter.runContainer(any())).thenReturn(
                new ManagedContainer("nanofaas-echo-r1", 1, endpoint, true));
        LocalManagedDeploymentProvider provider = new LocalManagedDeploymentProvider("test-runtime",
                new LocalDeploymentSettings(null, Duration.ofSeconds(5), Duration.ofMillis(10)),
                adapter, probe, factoryReturning(proxy));


        provider.provision(spec());

        verify(probe).awaitReady(endpoint, Duration.ofSeconds(5), Duration.ofMillis(10));
        verify(proxy).updateBackends(List.of(endpoint));
    }

    @Test
    void reconcileUsesDiscoveredEndpointAndTheBackendNamingHooks() {
        ContainerRuntimeAdapter adapter = mock(ContainerRuntimeAdapter.class);
        EndpointProbe probe = mock(EndpointProbe.class);
        ManagedReplicaSet proxy = mock(ManagedReplicaSet.class);
        when(adapter.listManagedContainers("echo")).thenReturn(List.of(
                new ManagedContainer("owned-echo-instance1", 1, "http://10.90.0.5:8080", true)));
        LocalManagedDeploymentProvider provider = new LocalManagedDeploymentProvider("test-runtime",
                new LocalDeploymentSettings(null, Duration.ofSeconds(5), Duration.ofMillis(10)),
                adapter, probe, factoryReturning(proxy)) {
            @Override
            protected String containerNamePrefix(String functionName) {
                return "owned-" + functionName;
            }

            @Override
            protected String containerName(String functionName, int index) {
                return containerNamePrefix(functionName) + "-instance" + index;
            }
        };

        ProvisionResult result = provider.reconcile(spec(), 1,
                Map.of(ProvisionResult.CONTAINER_NAME_PREFIX, "owned-echo"));

        assertThat(result.backendId()).isEqualTo("test-runtime");
        assertThat(result.deploymentObjects()).containsEntry(ProvisionResult.CONTAINER_NAME_PREFIX, "owned-echo");
        verify(probe).awaitReady("http://10.90.0.5:8080", Duration.ofSeconds(5), Duration.ofMillis(10));
        verify(proxy).updateBackends(List.of("http://10.90.0.5:8080"));
    }

    @Test
    void oneShotDownscaleCannotRemoveContainerWithoutPhysicalDrain() {
        var adapter=mock(ContainerRuntimeAdapter.class); var probe=mock(EndpointProbe.class); var proxy=mock(ManagedReplicaSet.class);
        when(adapter.runContainer(any())).thenReturn(new ManagedContainer("nanofaas-echo-r1",1,"http://127.0.0.1:1234",true));
        var base=spec();
        var spec=new FunctionSpec(base.name(),base.image(),base.command(),Map.of("NANOFAAS_ONE_SHOT_PROFILE","true","NANOFAAS_MAX_CONCURRENT_HANDLERS","1"),base.resources(),base.timeoutMs(),4,base.queueSize(),base.maxRetries(),null,base.executionMode(),base.runtimeMode(),null,base.scalingConfig());
        var provider=new LocalManagedDeploymentProvider("test-runtime",new LocalDeploymentSettings(null,Duration.ofMillis(100),Duration.ofMillis(10)),adapter,probe,factoryReturning(proxy));
        provider.provision(spec);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> provider.setReplicas("echo",0)).isInstanceOf(IllegalStateException.class);
        verify(proxy).beginDrain("http://127.0.0.1:1234");
        verify(adapter,org.mockito.Mockito.never()).removeContainer(anyString());
        when(proxy.awaitDrained(anyString(),any())).thenReturn(true);
        provider.setReplicas("echo",0); verify(adapter).removeContainer("nanofaas-echo-r1");
    }

    /** #314: two replicas at 2^30 each overflowed int to a global limit of one. */
    @Test
    void aLargeConcurrencyClampsTheGlobalLimitInsteadOfWrapping() {
        ContainerRuntimeAdapter adapter = mock(ContainerRuntimeAdapter.class);
        ManagedReplicaSet proxy = mock(ManagedReplicaSet.class);
        when(adapter.listManagedContainers("echo")).thenReturn(List.of(
                new ManagedContainer("nanofaas-echo-r1", 1, "http://10.90.0.5:8080", true),
                new ManagedContainer("nanofaas-echo-r2", 2, "http://10.90.0.6:8080", true)));
        LocalManagedDeploymentProvider provider = new LocalManagedDeploymentProvider("test-runtime",
                new LocalDeploymentSettings(null, Duration.ofSeconds(5), Duration.ofMillis(10)),
                adapter, mock(EndpointProbe.class), factoryReturning(proxy));
        var base = spec();
        var wide = new FunctionSpec(base.name(), base.image(), base.command(), base.env(), base.resources(),
                base.timeoutMs(), 1 << 30, base.queueSize(), base.maxRetries(), null, base.executionMode(),
                base.runtimeMode(), null, base.scalingConfig());

        provider.reconcile(wide, 2, Map.of(ProvisionResult.CONTAINER_NAME_PREFIX, "nanofaas-echo"));

        verify(proxy, org.mockito.Mockito.atLeastOnce())
                .updateLimits(Integer.MAX_VALUE, 1 << 30, Duration.ofMillis(30_000));
    }

    /** #315: after a rollout left index 2 empty below a healthy 3, a scale to three fills 2 instead of colliding with 3. */
    @Test
    void scalingFillsTheIndexAFailedRolloutLeftEmpty() {
        var adapter = mock(ContainerRuntimeAdapter.class);
        var provider = recoveredWithAFailedRollout(adapter);

        provider.setReplicas("echo", 3);

        verify(adapter, org.mockito.Mockito.times(2)).runContainer(org.mockito.ArgumentMatchers.argThat(c -> c.containerName().equals("nanofaas-echo-r2")));
        verify(adapter, org.mockito.Mockito.times(1)).runContainer(org.mockito.ArgumentMatchers.argThat(c -> c.containerName().equals("nanofaas-echo-r3")));
        assertThat(provider.getReplicaStatus("echo").desiredReplicas()).isEqualTo(3);
    }

    /** #316: retrying the same spec finishes the rollout: index 2 comes back and replica 1 gets the new spec. */
    @Test
    void retryingTheSameSpecFinishesAFailedRollout() {
        var adapter = mock(ContainerRuntimeAdapter.class);
        var provider = recoveredWithAFailedRollout(adapter);

        provider.updateSpec(updated());

        verify(adapter, org.mockito.Mockito.times(2)).runContainer(org.mockito.ArgumentMatchers.argThat(c -> c.containerName().equals("nanofaas-echo-r2")));
        verify(adapter).runContainer(org.mockito.ArgumentMatchers.argThat(c -> c.containerName().equals("nanofaas-echo-r1")
                && "1".equals(c.env().get("ROLLED"))));
        assertThat(provider.getReplicaStatus("echo").desiredReplicas()).isEqualTo(3);
    }

    private static FunctionSpec updated() {
        var base = spec();
        return new FunctionSpec(base.name(), base.image(), base.command(), Map.of("ROLLED", "1"), base.resources(),
                base.timeoutMs(), base.concurrency(), base.queueSize(), base.maxRetries(), null, base.executionMode(),
                base.runtimeMode(), null, base.scalingConfig());
    }

    /** Replicas 1..3 recovered; a rollout then replaces 3, removes 2 and fails to start it once. */
    private static LocalManagedDeploymentProvider recoveredWithAFailedRollout(ContainerRuntimeAdapter adapter) {
        when(adapter.listManagedContainers("echo")).thenReturn(List.of(
                new ManagedContainer("nanofaas-echo-r1", 1, "http://10.90.0.1:8080", true),
                new ManagedContainer("nanofaas-echo-r2", 2, "http://10.90.0.2:8080", true),
                new ManagedContainer("nanofaas-echo-r3", 3, "http://10.90.0.3:8080", true)));
        var failedOnce = new java.util.concurrent.atomic.AtomicBoolean();
        when(adapter.runContainer(any())).thenAnswer(invocation -> {
            ContainerInstanceSpec started = invocation.getArgument(0);
            if (started.containerName().equals("nanofaas-echo-r2") && failedOnce.compareAndSet(false, true)) {
                throw new IllegalStateException("start failed once");
            }
            int index = LocalManagedDeploymentProvider.replicaIndex(started.containerName());
            return new ManagedContainer(started.containerName(), index, "http://10.90.1." + index + ":8080", true);
        });
        var provider = new LocalManagedDeploymentProvider("test-runtime",
                new LocalDeploymentSettings(null, Duration.ofSeconds(5), Duration.ofMillis(10)),
                adapter, mock(EndpointProbe.class), factoryReturning(mock(ManagedReplicaSet.class)));
        provider.reconcile(spec(), 3, Map.of(ProvisionResult.CONTAINER_NAME_PREFIX, "nanofaas-echo"));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> provider.updateSpec(updated()))
                .hasMessageContaining("start failed once");
        return provider;
    }

    private static FunctionSpec spec() {
        return new FunctionSpec("echo", "img:latest", List.of(), Map.of(), null,
                30_000, 4, 100, 3, null, ExecutionMode.DEPLOYMENT, RuntimeMode.HTTP, null,
                new ScalingConfig(ScalingStrategy.INTERNAL, 1, 5,
                        List.of(new ScalingMetric("queue_depth", "5", null))));
    }

    private static ManagedReplicaPoolFactory factoryReturning(ManagedReplicaSet proxy) {
        ManagedReplicaPoolFactory factory = mock(ManagedReplicaPoolFactory.class);
        when(factory.create(anyString())).thenReturn(proxy);
        return factory;
    }
}
