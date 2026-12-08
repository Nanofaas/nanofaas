package it.unimib.datai.nanofaas.cli.commands.deploy;

import it.unimib.datai.nanofaas.cli.commands.RootCommand;
import it.unimib.datai.nanofaas.cli.commands.fn.FunctionApplier;
import it.unimib.datai.nanofaas.cli.image.BuildSpec;
import it.unimib.datai.nanofaas.cli.image.BuildSpecLoader;
import it.unimib.datai.nanofaas.cli.image.DockerBuildx;
import it.unimib.datai.nanofaas.cli.io.YamlIO;
import it.unimib.datai.nanofaas.common.model.ExecutionMode;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

@Command(name = "deploy", mixinStandardHelpOptions = true,
        description = "Build+push image (docker buildx) and apply the function spec.")
public class DeployCommand implements Runnable {

    @ParentCommand
    RootCommand root;

    @Option(names = {"-f", "--file"}, required = true, description = "Path to function YAML (includes x-cli.build).")
    Path file;

    @Option(names = {"--runtime"},
            defaultValue = "docker",
            description = "Container runtime to use (docker or podman).")
    String runtime;

    @Option(names = {"--local-image"},
            description = "Apply the build's immutable local image ID instead of its tag, for a container-local "
                    + "server sharing this runtime's image store. Requires x-cli.build.push: false and "
                    + "executionMode DEPLOYMENT.")
    boolean localImage;

    @Option(names = {"--replace"},
            description = "Allow destructive replacement (DELETE+POST) of immutable fields.")
    boolean replace;

    @Override
    public void run() {
        FunctionSpec desired = YamlIO.read(file, FunctionSpec.class);
        if (desired.image() == null || desired.image().isBlank()) {
            throw new IllegalArgumentException("Missing image in function spec: " + file);
        }

        BuildSpec build = BuildSpecLoader.load(file);
        if (!localImage) {
            DockerBuildx.run(desired.image(), build, runtime);
            FunctionApplier.apply(root.controlPlaneClient(), desired, replace);
            return;
        }
        if (build.push()) {
            throw new IllegalArgumentException("--local-image requires x-cli.build.push: false");
        }
        if (desired.executionMode() != null && desired.executionMode() != ExecutionMode.DEPLOYMENT) {
            throw new IllegalArgumentException("--local-image requires executionMode DEPLOYMENT");
        }
        String id;
        try {
            Path dir = Files.createTempDirectory("nanofaas-image-id-");
            Path iidfile = dir.resolve("iid");
            try {
                DockerBuildx.run(desired.image(), build, runtime, iidfile);
                id = verifiedLocalId(Files.readString(iidfile));
            } finally {
                Files.deleteIfExists(iidfile);
                Files.deleteIfExists(dir);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read the local image ID written by " + runtime, e);
        }
        FunctionSpec local = new FunctionSpec(desired.name(), id, desired.command(), desired.env(),
                desired.resources(), desired.timeoutMs(), desired.concurrency(), desired.queueSize(),
                desired.maxRetries(), desired.endpointUrl(), desired.executionMode(), desired.runtimeMode(),
                desired.runtimeCommand(), desired.scalingConfig(), desired.imagePullSecrets(), desired.offload());
        FunctionApplier.apply(root.controlPlaneClient(), local, replace);
    }

    /** The iidfile's ID, once the runtime's own store resolves it to the same 64 digits. */
    private String verifiedLocalId(String written) throws IOException {
        String requested = fullImageId(written, "the build's --iidfile");
        Process inspect = new ProcessBuilder(runtime, "image", "inspect", "--format", "{{.Id}}", requested)
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        String output = new String(inspect.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        try {
            if (inspect.waitFor() != 0) {
                throw new IllegalStateException("Built image " + requested + " is not in the local " + runtime + " image store");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted inspecting " + requested, e);
        }
        String inspected = fullImageId(output, runtime + " image inspect");
        if (!inspected.equals(requested)) {
            throw new IllegalStateException("Built image ID " + requested + " does not match the local ID " + inspected);
        }
        return requested;
    }

    /** Docker writes sha256:&lt;hex&gt;; Podman may omit the prefix. */
    private static String fullImageId(String raw, String source) {
        String text = raw.strip();
        String hex = text.startsWith("sha256:") ? text.substring(7) : text;
        if (!hex.matches("[0-9a-fA-F]{64}")) {
            throw new IllegalStateException(source + " did not report a full sha256 image ID: '" + text + "'");
        }
        return "sha256:" + hex.toLowerCase(Locale.ROOT);
    }
}
