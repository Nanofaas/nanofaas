package it.unimib.datai.nanofaas.modules.containerdeploymentprovider;

import it.unimib.datai.nanofaas.containerdeployment.ContainerInstanceSpec;
import it.unimib.datai.nanofaas.containerdeployment.ManagedContainer;

import it.unimib.datai.nanofaas.common.model.ResourceQuantity;
import it.unimib.datai.nanofaas.common.model.ResourceSpec;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class CliContainerRuntimeAdapterTest {

    @Test
    void failedRemovalKeepsPhysicalReplicaAndRetryRemovesIt() {
        var executor=new RecordingCliCommandExecutor();
        var proxy=org.mockito.Mockito.mock(it.unimib.datai.nanofaas.containerdeployment.ManagedReplicaSet.class);
        var provider=provider(executor,proxy);
        var provision=provider.provision(spec());
        String prefix=provision.deploymentObjects().get(it.unimib.datai.nanofaas.controlplane.deployment.ProvisionResult.CONTAINER_NAME_PREFIX);
        executor.withResult(ExecutionResult.success("removed r3"))
                .withResult(ExecutionResult.failure(1,"removal denied"))
                .withResult(ExecutionResult.success(prefix+"-r1\n"+prefix+"-r2\n"));
        org.assertj.core.api.Assertions.assertThatThrownBy(()->provider.setReplicas("echo",1))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("removal denied");
        assertThat(provider.getReplicaStatus("echo").desiredReplicas()).isEqualTo(2);
        org.mockito.Mockito.verify(proxy).updateBackends(List.of(backend(executor,prefix+"-r1"),backend(executor,prefix+"-r2")));
        executor.withResult(ExecutionResult.success("removed r2"));
        provider.setReplicas("echo",1);
        assertThat(provider.getReplicaStatus("echo").desiredReplicas()).isEqualTo(1);
        assertThat(executor.commands().stream().filter(c->c.contains("rm")).toList()).containsExactly(
                List.of("docker","rm","-f",prefix+"-r3"),
                List.of("docker","rm","-f",prefix+"-r2"),
                List.of("docker","rm","-f",prefix+"-r2"));
    }

    @Test
    void failedDiscoveryCannotCompleteDeprovisionAndDiscardOwnership() {
        var executor=new RecordingCliCommandExecutor();
        var proxy=org.mockito.Mockito.mock(it.unimib.datai.nanofaas.containerdeployment.ManagedReplicaSet.class);
        var provider=provider(executor,proxy);
        provider.provision(spec());
        executor.withResult(ExecutionResult.failure(1,"daemon unavailable"));
        org.assertj.core.api.Assertions.assertThatThrownBy(()->provider.deprovision("echo"))
                .isInstanceOf(it.unimib.datai.nanofaas.controlplane.deployment.PartialDeprovisionException.class)
                .hasRootCauseMessage("Failed to list managed containers of 'echo': daemon unavailable");
        org.assertj.core.api.Assertions.assertThatThrownBy(()->provider.provision(spec()))
                .hasMessageContaining("pending removal");
        provider.deprovision("echo");
        provider.provision(spec());
        assertThat(provider.getReplicaStatus("echo").desiredReplicas()).isEqualTo(3);
    }

    @Test
    void unsuccessfulRemovalIsIdempotentOnlyAfterSuccessfulAbsenceCheck() {
        var executor=new RecordingCliCommandExecutor()
                .withResult(ExecutionResult.failure(1,"No such container: gone"))
                .withResult(ExecutionResult.failure(1,"daemon unavailable"))
                .withResult(ExecutionResult.failure(1,"No such container: gone"))
                .withResult(ExecutionResult.success("unrelated\n"));
        var adapter=new CliContainerRuntimeAdapter("docker",executor,null,"127.0.0.1",()->18080);
        org.assertj.core.api.Assertions.assertThatThrownBy(()->adapter.removeContainer("gone"))
                .hasMessageContaining("No such container");
        adapter.removeContainer("gone");
        assertThat(executor.commands()).containsExactly(
                List.of("docker","rm","-f","gone"),List.of("docker","ps","-a","--format","{{.Names}}"),
                List.of("docker","rm","-f","gone"),List.of("docker","ps","-a","--format","{{.Names}}"));
    }

    /** The endpoint a replica was started on: replicas start concurrently and draw ports in no fixed order. */
    private static String backend(RecordingCliCommandExecutor executor, String container) {
        List<String> run = executor.commands().stream()
                .filter(command -> command.contains("run") && command.contains(container)).findFirst().orElseThrow();
        String[] published = run.get(run.indexOf("-p") + 1).split(":");
        return "http://127.0.0.1:" + published[published.length - 2];
    }

    private static ContainerLocalDeploymentProvider provider(RecordingCliCommandExecutor executor,
            it.unimib.datai.nanofaas.containerdeployment.ManagedReplicaSet proxy) {
        var ports=new java.util.concurrent.atomic.AtomicInteger(18080);
        var adapter=new CliContainerRuntimeAdapter("docker",executor,null,"127.0.0.1",ports::getAndIncrement);
        var factory=org.mockito.Mockito.mock(it.unimib.datai.nanofaas.containerdeployment.ManagedReplicaPoolFactory.class);
        org.mockito.Mockito.when(factory.create("echo")).thenReturn(proxy);
        var probe=org.mockito.Mockito.mock(it.unimib.datai.nanofaas.containerdeployment.EndpointProbe.class);
        org.mockito.Mockito.when(probe.isReady(org.mockito.ArgumentMatchers.anyString())).thenReturn(true);
        return new ContainerLocalDeploymentProvider(adapter,
                new ContainerLocalProperties("docker","127.0.0.1",java.time.Duration.ofSeconds(1),java.time.Duration.ofMillis(10),null),probe,factory);
    }

    private static it.unimib.datai.nanofaas.common.model.FunctionSpec spec() {
        return new it.unimib.datai.nanofaas.common.model.FunctionSpec("echo","img",List.of(),Map.of(),null,
                30000,4,100,3,null,it.unimib.datai.nanofaas.common.model.ExecutionMode.DEPLOYMENT,
                it.unimib.datai.nanofaas.common.model.RuntimeMode.HTTP,null,
                new it.unimib.datai.nanofaas.common.model.ScalingConfig(it.unimib.datai.nanofaas.common.model.ScalingStrategy.INTERNAL,3,5,List.of()));
    }

    @Test
    void nameConflictNeverDeletesExistingContainer() {
        var executor = new RecordingCliCommandExecutor()
                .withResult(ExecutionResult.failure(125, "container name already in use"));
        var adapter = new CliContainerRuntimeAdapter("docker", executor, null, "127.0.0.1", () -> 18080);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> adapter.runContainer(instance(null)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(executor.commands()).noneMatch(command -> command.contains("rm"));
    }

    @Test void immutableLocalImageNeverFallsBackToMutablePull() {
        String id="sha256:"+"a".repeat(64);
        var executor=new RecordingCliCommandExecutor().withResult(ExecutionResult.success(id+"\n")).withResult(ExecutionResult.success("sha256:"+"b".repeat(64)));
        var adapter=new CliContainerRuntimeAdapter("docker",executor,null,"127.0.0.1",()->18080);
        adapter.pullImage(id);
        org.assertj.core.api.Assertions.assertThatThrownBy(()->adapter.pullImage(id)).isInstanceOf(IllegalStateException.class);
        assertThat(executor.commands()).containsExactly(List.of("docker","image","inspect","--format","{{.Id}}",id),List.of("docker","image","inspect","--format","{{.Id}}",id));
    }

    @Test void immutableLocalImageAcceptsPodmansUnprefixedIdOnlyWhenAllDigitsMatch() {
        String hex="273aa67194a96bda23d932fa85bba427db621fc988b49d6128ebe292358f8500";
        String id="sha256:"+hex;
        var executor=new RecordingCliCommandExecutor()
                .withResult(ExecutionResult.success(hex+"\n"))
                .withResult(ExecutionResult.success(hex.substring(1)+"\n"))
                .withResult(ExecutionResult.success("b"+hex.substring(1)+"\n"))
                .withResult(ExecutionResult.success("\n"))
                .withResult(ExecutionResult.success(hex.toUpperCase()+"\n"));
        var adapter=new CliContainerRuntimeAdapter("podman",executor,null,"127.0.0.1",()->18080);
        adapter.pullImage(id);
        for(int i=0;i<4;i++) org.assertj.core.api.Assertions.assertThatThrownBy(()->adapter.pullImage(id)).isInstanceOf(IllegalStateException.class);
        assertThat(executor.commands()).allMatch(command -> command.get(1).equals("image"));
    }

    /** #312: a port lookup that keeps failing is an error, not an observed absence that reconcile would replace. */
    @Test
    void listManagedContainers_failsWhenThePortCannotBeObserved() {
        RecordingCliCommandExecutor executor = new RecordingCliCommandExecutor()
                .withResult(ExecutionResult.success("nanofaas-echo-r1\trunning\n"))
                .withResult(ExecutionResult.failure(1, "Cannot connect to the Docker daemon"))
                .withResult(ExecutionResult.failure(1, "Cannot connect to the Docker daemon"))
                .withResult(ExecutionResult.failure(1, "Cannot connect to the Docker daemon"));
        CliContainerRuntimeAdapter adapter = new CliContainerRuntimeAdapter("docker", executor, null, "127.0.0.1", () -> 18080);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> adapter.listManagedContainers("echo"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("nanofaas-echo-r1");
    }

    @Test
    void listManagedContainers_reportsAPortTheRuntimeSaysIsNotPublishedAsAbsent() {
        RecordingCliCommandExecutor executor = new RecordingCliCommandExecutor()
                .withResult(ExecutionResult.success("nanofaas-echo-r1\trunning\n"))
                .withResult(ExecutionResult.failure(1, "Error: No public port '8080/tcp' published for nanofaas-echo-r1"));
        CliContainerRuntimeAdapter adapter = new CliContainerRuntimeAdapter("docker", executor, null, "127.0.0.1", () -> 18080);

        assertThat(adapter.listManagedContainers("echo"))
                .containsExactly(new ManagedContainer("nanofaas-echo-r1", 1, null, true));
    }

    @Test
    void listManagedContainers_recognizesPodmanRunningStateButNotPausedOrExited() {
        RecordingCliCommandExecutor executor = new RecordingCliCommandExecutor()
                .withResult(ExecutionResult.success("nanofaas-echo-r1\tUp Less than a second ago\n"
                        + "nanofaas-echo-r2\tpaused\nnanofaas-echo-r3\tExited (0) 2 seconds ago\n"))
                .withResult(ExecutionResult.success("0.0.0.0:31001"));
        CliContainerRuntimeAdapter adapter = new CliContainerRuntimeAdapter("podman", executor, null, "127.0.0.1", () -> 18080);

        assertThat(adapter.listManagedContainers("echo")).containsExactly(
                new ManagedContainer("nanofaas-echo-r1", 1, "http://127.0.0.1:31001", true),
                new ManagedContainer("nanofaas-echo-r2", 2, null, false),
                new ManagedContainer("nanofaas-echo-r3", 3, null, false));
    }

    /** #309: the port is published on bindHost when it is an address Docker can bind, never on every interface by omission. */
    @Test
    void runContainer_publishesOnTheBindAddress() {
        assertThat(publishedWith("127.0.0.1")).isEqualTo("127.0.0.1:18080:8080");
        assertThat(publishedWith("localhost")).isEqualTo("127.0.0.1:18080:8080");
        assertThat(publishedWith("::1")).isEqualTo("[::1]:18080:8080");
        assertThat(publishedWith("[::1]")).isEqualTo("[::1]:18080:8080");
        // A name such as host.docker.internal is where the control plane connects, not an address to bind.
        assertThat(publishedWith("host.docker.internal")).isEqualTo("18080:8080");
    }

    private static String publishedWith(String bindHost) {
        RecordingCliCommandExecutor executor = new RecordingCliCommandExecutor()
                .withResult(ExecutionResult.success(""))
                .withResult(ExecutionResult.success(""));
        new CliContainerRuntimeAdapter("docker", executor, null, bindHost, () -> 18080).runContainer(
                new ContainerInstanceSpec("nanofaas-echo-r1", "img:latest", List.of(), new LinkedHashMap<>(), null, null));
        List<String> run = executor.commands().stream().filter(c -> c.contains("run")).findFirst().orElseThrow();
        return run.get(run.indexOf("-p") + 1);
    }

    @Test
    void isAvailable_returnsFalseWhenVersionCommandFails() {
        RecordingCliCommandExecutor executor = new RecordingCliCommandExecutor()
                .withResult(ExecutionResult.failure(1, "missing runtime"));
        CliContainerRuntimeAdapter adapter = new CliContainerRuntimeAdapter("nerdctl", executor, null, "127.0.0.1", () -> 18080);

        assertThat(adapter.isAvailable()).isFalse();
        assertThat(executor.commands()).containsExactly(List.of("nerdctl", "version"));
    }

    @Test
    void runContainer_buildsDockerCompatibleCommand() {
        RecordingCliCommandExecutor executor = new RecordingCliCommandExecutor()
                .withResult(ExecutionResult.success(""))
                .withResult(ExecutionResult.success(""));
        CliContainerRuntimeAdapter adapter = new CliContainerRuntimeAdapter("podman", executor, null, "127.0.0.1", () -> 18080);

        ManagedContainer managed = adapter.runContainer(new ContainerInstanceSpec(
                "nanofaas-echo-r1",
                "img:latest",
                List.of("java", "-jar", "app.jar"),
                new LinkedHashMap<>(Map.of(
                        "FUNCTION_NAME", "echo",
                        "WARM", "true"
                )),
                new ResourceSpec(
                        new ResourceQuantity(new BigDecimal("0.25"), 256),
                        new ResourceQuantity(BigDecimal.ONE, 512)
                ),
                null
        ));

        assertThat(managed).isEqualTo(new ManagedContainer("nanofaas-echo-r1", 1, "http://127.0.0.1:18080", true));
        assertThat(executor.commands()).containsExactly(
                List.of(
                        "podman", "run", "-d",
                        "--name", "nanofaas-echo-r1",
                        "-p", "127.0.0.1:18080:8080",
                        "--cpu-shares", "256",
                        "--cpus", "1",
                        "--memory-reservation", "256m",
                        "--memory", "512m",
                        "-e", "FUNCTION_NAME=echo",
                        "-e", "WARM=true",
                        "img:latest",
                        "java", "-jar", "app.jar"
                )
        );
    }

    @Test
    void runContainer_omitsRedundantMemoryReservation() {
        RecordingCliCommandExecutor executor = new RecordingCliCommandExecutor();
        CliContainerRuntimeAdapter adapter = new CliContainerRuntimeAdapter("docker", executor, null, "127.0.0.1", () -> 18080);

        adapter.runContainer(instance(new ResourceSpec(
                new ResourceQuantity(null, 256),
                new ResourceQuantity(null, 256)
        )));

        assertThat(executor.commands().getFirst())
                .contains("--memory", "256m")
                .doesNotContain("--memory-reservation");
    }

    @Test
    void runContainer_withoutResources_omitsResourceFlags() {
        RecordingCliCommandExecutor executor = new RecordingCliCommandExecutor();
        CliContainerRuntimeAdapter adapter = new CliContainerRuntimeAdapter("docker", executor, null, "127.0.0.1", () -> 18080);

        adapter.runContainer(instance(null));

        assertThat(executor.commands().getFirst())
                .doesNotContain("--cpu-shares", "--cpus", "--memory-reservation", "--memory");
    }

    private static ContainerInstanceSpec instance(ResourceSpec resources) {
        return new ContainerInstanceSpec("fn-r1", "img", List.of(), Map.of(), resources, null);
    }

    private static final class RecordingCliCommandExecutor implements CliCommandExecutor {
        private final List<List<String>> commands = new ArrayList<>();
        private final List<ExecutionResult> results = new ArrayList<>();

        synchronized RecordingCliCommandExecutor withResult(ExecutionResult result) {
            results.add(result);
            return this;
        }

        synchronized List<List<String>> commands() {
            return List.copyOf(commands);
        }

        @Override
        public synchronized ExecutionResult run(List<String> command) {
            commands.add(List.copyOf(command));
            if (results.isEmpty()) {
                return ExecutionResult.success("");
            }
            return results.removeFirst();
        }
    }

    @Test
    void pinsEveryContainerToTheSharedCoreSetWhenOneIsConfigured() {
        // A per-function CPU limit caps each container separately, so on a host with spare cores
        // the functions never compete: two with four CPUs each on an eleven-core machine barely
        // affected one another. Sharing a core set is what makes capacity a quantity they divide.
        RecordingCliCommandExecutor executor = new RecordingCliCommandExecutor()
                .withResult(ExecutionResult.success(""))
                .withResult(ExecutionResult.success(""));
        CliContainerRuntimeAdapter adapter =
                new CliContainerRuntimeAdapter("docker", executor, "0-3", "127.0.0.1", () -> 18080);

        adapter.runContainer(new ContainerInstanceSpec(
                "nanofaas-echo-r1", "img:latest", List.of(), Map.of(), null, null));

        assertThat(executor.commands().getFirst()).containsSequence("--cpuset-cpus", "0-3");
    }

    @Test
    void leavesTheCoreSetAloneWhenNoneIsConfigured() {
        RecordingCliCommandExecutor executor = new RecordingCliCommandExecutor()
                .withResult(ExecutionResult.success(""))
                .withResult(ExecutionResult.success(""));
        CliContainerRuntimeAdapter adapter = new CliContainerRuntimeAdapter("docker", executor, null, "127.0.0.1", () -> 18080);

        adapter.runContainer(new ContainerInstanceSpec(
                "nanofaas-echo-r1", "img:latest", List.of(), Map.of(), null, null));

        assertThat(executor.commands().getFirst()).doesNotContain("--cpuset-cpus");
    }

    @Test
    void runContainer_passesOwnershipLabels() {
        RecordingCliCommandExecutor executor = new RecordingCliCommandExecutor()
                .withResult(ExecutionResult.success(""))
                .withResult(ExecutionResult.success(""));
        CliContainerRuntimeAdapter adapter = new CliContainerRuntimeAdapter("docker", executor, null, "127.0.0.1", () -> 18080);

        adapter.runContainer(new ContainerInstanceSpec(
                "nanofaas-echo-r1", "img:latest", List.of(), Map.of(), null,
                Map.of(
                        ContainerLocalDeploymentProvider.MANAGED_LABEL, "true",
                        ContainerLocalDeploymentProvider.FUNCTION_LABEL, "echo",
                        ContainerLocalDeploymentProvider.REPLICA_LABEL, "1")
        ));

        assertThat(executor.commands().getFirst()).containsSubsequence(
                "--label", "io.nanofaas.function=echo",
                "--label", "io.nanofaas.managed=true",
                "--label", "io.nanofaas.replica=1"
        );
    }

    @Test
    void listManagedContainers_returnsRunningAndStoppedOwnedReplicasWithIndexAndHostPort() {
        RecordingCliCommandExecutor executor = new RecordingCliCommandExecutor()
                .withResult(ExecutionResult.success("nanofaas-echo-r1\trunning\nnanofaas-echo-r2\texited\n"))
                .withResult(ExecutionResult.success("0.0.0.0:31001"));
        CliContainerRuntimeAdapter adapter = new CliContainerRuntimeAdapter("docker", executor, null, "127.0.0.1", () -> 18080);

        assertThat(adapter.listManagedContainers("echo")).containsExactly(
                new ManagedContainer("nanofaas-echo-r1", 1, "http://127.0.0.1:31001", true),
                new ManagedContainer("nanofaas-echo-r2", 2, null, false)
        );

        assertThat(executor.commands()).containsExactly(
                List.of(
                        "docker", "ps", "-a",
                        "--filter", "label=io.nanofaas.managed=true",
                        "--filter", "label=io.nanofaas.function=echo",
                        "--format", "{{.Names}}\t{{.State}}"),
                List.of("docker", "port", "nanofaas-echo-r1", "8080/tcp")
        );
    }
}