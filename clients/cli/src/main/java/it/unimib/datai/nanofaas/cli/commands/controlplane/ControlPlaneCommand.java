package it.unimib.datai.nanofaas.cli.commands.controlplane;

import it.unimib.datai.nanofaas.cli.commands.RootCommand;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.ParentCommand;

@Command(
        name = "control-plane",
        mixinStandardHelpOptions = true,
        description = "Inspect the control-plane build and API contract.",
        subcommands = {
                ControlPlaneInfoCommand.class,
                ControlPlaneContractCommand.class
        }
)
public class ControlPlaneCommand {

    @ParentCommand
    public RootCommand root;

    public static void addSubcommand(CommandLine root, Object command) {
        root.getSubcommands().get("control-plane").addSubcommand(command);
    }
}
