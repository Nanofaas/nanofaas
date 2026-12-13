package it.unimib.datai.nanofaas.modules.containerddeploymentprovider.cli;

import org.junit.jupiter.api.Test;
import picocli.CommandLine;

import static org.assertj.core.api.Assertions.assertThat;

class CliNoopTest {
    @Test
    void registrationLeavesCommandTreeUnchanged() {
        CommandLine root = new CommandLine(CommandLine.Model.CommandSpec.create().name("root"));

        CliNoop.register(root);

        assertThat(root.getSubcommands()).isEmpty();
    }
}
