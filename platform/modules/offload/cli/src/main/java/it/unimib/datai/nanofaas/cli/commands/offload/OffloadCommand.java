package it.unimib.datai.nanofaas.cli.commands.offload;

import it.unimib.datai.nanofaas.cli.commands.RootCommand;
import picocli.CommandLine.Command;
import picocli.CommandLine.ParentCommand;

@Command(
        name = "offload",
        mixinStandardHelpOptions = true,
        description = "Inspect offload operations.",
        subcommands = OffloadCommand.StatusCommand.class
)
public class OffloadCommand {
    @ParentCommand
    public RootCommand root;

    @Command(name = "status", mixinStandardHelpOptions = true,
            description = "Get one-shot offload status.")
    public static class StatusCommand implements Runnable {
        @ParentCommand
        OffloadCommand parent;

        @Override
        public void run() {
            try {
                System.out.println(parent.root.controlPlaneClient()
                        .getJson("v1/admin/offload/one-shot/status").toPrettyString());
            } catch (it.unimib.datai.nanofaas.cli.http.ControlPlaneHttpException e) {
                if (e.getStatus() == 404) {
                    throw new IllegalArgumentException(
                            "One-shot offload status is unavailable (the offload admin API may be disabled).", e);
                }
                throw e;
            }
        }
    }
}
