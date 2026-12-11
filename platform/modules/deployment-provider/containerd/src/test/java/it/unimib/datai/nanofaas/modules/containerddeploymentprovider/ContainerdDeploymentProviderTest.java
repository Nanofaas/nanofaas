package it.unimib.datai.nanofaas.modules.containerddeploymentprovider;

import it.unimib.datai.nanofaas.common.model.ExecutionMode;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.common.model.ScalingConfig;
import it.unimib.datai.nanofaas.containerdeployment.ContainerRuntimeAdapter;
import it.unimib.datai.nanofaas.containerdeployment.EndpointProbe;
import it.unimib.datai.nanofaas.containerdeployment.ManagedReplicaSet;
import it.unimib.datai.nanofaas.containerdeployment.ManagedReplicaPoolFactory;
import it.unimib.datai.nanofaas.controlplane.deployment.ProvisionResult;
import org.junit.jupiter.api.Test;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ContainerdDeploymentProviderTest {
    private final ContainerdDeploymentProvider provider = new ContainerdDeploymentProvider(
            mock(ContainerRuntimeAdapter.class),
            ContainerdProperties.defaults(Map.of("HOME", "/home/service", "XDG_RUNTIME_DIR", "/run/user/1000")),
            mock(EndpointProbe.class), mock(ManagedReplicaPoolFactory.class));

    @Test
    void namesAreDeterministicBoundedAndAvoidNormalizationCollisions() {
        String longName = "Very Long Function Name With Punctuation_and-many-more-segments".repeat(3);
        assertThat(provider.containerName(longName, Integer.MAX_VALUE)).hasSizeLessThanOrEqualTo(76);
        assertThat(provider.containerName("hello.world", 1)).isNotEqualTo(provider.containerName("hello-world", 1));
        assertThat(provider.containerName("hello.world", 1)).endsWith("-r1");
        assertThat(provider.containerName("hello.world", 2)).endsWith("-r2");
        assertThat(provider.containerName("hello.world", 1)).isEqualTo(provider.containerName("hello.world", 1));
        assertThat(provider.backendId()).isEqualTo("containerd");
    }

    @Test
    void supportsOnlyDeploymentWithoutPullSecrets() {
        assertThat(provider.supports(spec(ExecutionMode.DEPLOYMENT, null))).isTrue();
        assertThat(provider.supports(spec(ExecutionMode.LOCAL, null))).isFalse();
        assertThat(provider.supports(spec(ExecutionMode.DEPLOYMENT, java.util.List.of("secret")))).isFalse();
    }

    @Test
    void provisionPersistsTheActualHashedNamePrefix() {
        ManagedReplicaPoolFactory factory = mock(ManagedReplicaPoolFactory.class);
        ManagedReplicaSet proxy = mock(ManagedReplicaSet.class);
        when(factory.create("hello.world")).thenReturn(proxy);
        ContainerdDeploymentProvider deployment = new ContainerdDeploymentProvider(
                mock(ContainerRuntimeAdapter.class),
                ContainerdProperties.defaults(Map.of("HOME", "/home/service", "XDG_RUNTIME_DIR", "/run/user/1000")),
                mock(EndpointProbe.class), factory);
        FunctionSpec zeroReplicas = new FunctionSpec("hello.world", "echo:1", null, null, null,
                null, null, null, null, null, ExecutionMode.DEPLOYMENT, null, null,
                new ScalingConfig(null, 0, 0, null));

        ProvisionResult result = deployment.provision(zeroReplicas);

        assertThat(result.deploymentObjects()).containsEntry(ProvisionResult.CONTAINER_NAME_PREFIX,
                deployment.containerName("hello.world", 1).replace("-r1", ""));
    }

    /** #317: a record names the containerd namespace it was created in; another namespace may not adopt or delete it. */
    @Test
    void aRecordFromAnotherNamespaceIsRefused() {
        ContainerdDeploymentProvider original = inNamespace("original");
        ContainerdDeploymentProvider other = inNamespace("other");
        ManagedReplicaSet proxy = mock(ManagedReplicaSet.class);
        FunctionSpec echo = new FunctionSpec("echo", "echo:1", null, null, null,
                null, null, null, null, null, ExecutionMode.DEPLOYMENT, null, null,
                new ScalingConfig(null, 0, 0, null));
        Map<String, String> saved = original.provision(echo).deploymentObjects();

        assertThat(saved).containsEntry(ProvisionResult.NAMESPACE, "original");
        assertThatThrownBy(() -> other.verifyDeploymentObjects("echo", saved))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("original");
        assertThatThrownBy(() -> other.reconcile(echo, 0, saved))
                .isInstanceOf(IllegalArgumentException.class);
        original.verifyDeploymentObjects("echo", saved);
    }

    private static ContainerdDeploymentProvider inNamespace(String namespace) {
        ManagedReplicaPoolFactory factory = mock(ManagedReplicaPoolFactory.class);
        when(factory.create(org.mockito.ArgumentMatchers.anyString())).thenReturn(mock(ManagedReplicaSet.class));
        ContainerRuntimeAdapter adapter = mock(ContainerRuntimeAdapter.class);
        return new ContainerdDeploymentProvider(adapter,
                new ContainerdProperties("/run/user/1000/containerd/containerd.sock", namespace, null, null,
                        null, java.nio.file.Path.of("/home/service/.config/cni/net.d"),
                        java.nio.file.Path.of("/home/service/.local/share/nanofaas/cni"),
                        java.nio.file.Path.of("/home/service/.local/share/nanofaas/containerd"), null, null, null, null, null,
                        null, null, null, null, null, null),
                mock(EndpointProbe.class), factory);
    }

    private static FunctionSpec spec(ExecutionMode mode, java.util.List<String> secrets) {
        return new FunctionSpec("echo", "echo:1", null, null, null, null, null,
                null, null, null, mode, null, null, null, secrets);
    }

    @Test
    void namePrefixTrimsSeparatorsIncludingATruncatedTail() {
        assertThat(ContainerdDeploymentProvider.namePrefix("--Hello.World--"))
                .matches("nanofaas-hello-world-[0-9a-f]{10}");
        assertThat(ContainerdDeploymentProvider.namePrefix("a".repeat(43) + ".b"))
                .matches("nanofaas-a{43}-[0-9a-f]{10}");
        assertThat(ContainerdDeploymentProvider.namePrefix("..."))
                .matches("nanofaas-fn-[0-9a-f]{10}");
    }
}
