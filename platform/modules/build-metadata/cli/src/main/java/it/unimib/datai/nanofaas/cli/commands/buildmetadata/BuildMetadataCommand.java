package it.unimib.datai.nanofaas.cli.commands.buildmetadata;

import it.unimib.datai.nanofaas.cli.commands.RootCommand;
import it.unimib.datai.nanofaas.cli.CliRegistry;
import it.unimib.datai.nanofaas.cli.commands.controlplane.ControlPlaneInfoCommand;
import it.unimib.datai.nanofaas.cli.http.BuildMetadata;
import it.unimib.datai.nanofaas.cli.http.ControlPlaneClient;
import it.unimib.datai.nanofaas.cli.http.ControlPlaneHttpException;
import java.util.Map;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.ParentCommand;

@Command(name = "build-metadata", mixinStandardHelpOptions = true,
        description = "Show control-plane build and runtime metadata.")
public class BuildMetadataCommand implements Runnable {
    private static final String PATH = "modules/build-metadata";

    public static void register(CommandLine root) {
        ControlPlaneInfoCommand info = root.getSubcommands().get("control-plane")
                .getSubcommands().get("info").getCommand();
        info.metadataProvider(BuildMetadataCommand::metadataOrNull);
        if (CliRegistry.RECIPE) root.addSubcommand(new BuildMetadataCommand());
    }

    private static BuildMetadata metadataOrNull(ControlPlaneClient client) {
        try {
            return client.exchange("GET", PATH, null, Map.of(), 200, BuildMetadata.class);
        } catch (ControlPlaneHttpException failure) {
            if (failure.getStatus() == 404) return null;
            throw failure;
        }
    }

    @ParentCommand
    public RootCommand root;

    @Override
    public void run() {
        System.out.println(root.controlPlaneClient().getJson(PATH).toPrettyString());
    }
}
