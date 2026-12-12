package it.unimib.datai.nanofaas.cli.commands.controlplane.config;

import com.fasterxml.jackson.databind.JsonNode;
import it.unimib.datai.nanofaas.cli.http.RuntimeConfigClient;
import it.unimib.datai.nanofaas.cli.http.ControlPlaneHttpException;
import it.unimib.datai.nanofaas.cli.http.HttpJson;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;
import picocli.CommandLine.Parameters;

import java.nio.file.Path;

@SuppressWarnings("java:S106") // CLI product output must go to stdout for pipes/scripts; a logger is wrong here.
@Command(name = "validate", mixinStandardHelpOptions = true,
        description = "Validate a runtime-configuration patch for a namespace.")
public class ControlPlaneConfigValidateCommand implements Runnable {

    @ParentCommand
    ControlPlaneConfigCommand parent;

    @Parameters(index = "0", description = "Runtime-config namespace.")
    String namespace;

    @Option(names = {"-f", "--file"}, required = true, description = "Path to values YAML.")
    Path file;

    @Override
    public void run() {
        var transport = parent.parent.root.controlPlaneClient();
        if (!transport.capabilities().runtimeConfig()) {
            throw new IllegalStateException(
                    "Runtime configuration is not supported by this control-plane build");
        }
        RuntimeConfigInput input = RuntimeConfigInput.load(file);
        var client = new RuntimeConfigClient(transport);
        try {
            JsonNode result = client.validateRuntimeConfig(namespace, input.values());
            System.out.println(new HttpJson().toJson(result));
        } catch (ControlPlaneHttpException e) {
            throw RuntimeConfigErrorMapper.map(e);
        }
    }
}
