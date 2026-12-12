package it.unimib.datai.nanofaas.cli.commands.forecasting;

import com.fasterxml.jackson.databind.JsonNode;
import it.unimib.datai.nanofaas.cli.commands.RootCommand;
import it.unimib.datai.nanofaas.cli.http.ControlPlaneHttpException;
import it.unimib.datai.nanofaas.cli.io.JsonInput;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParentCommand;

import java.nio.file.Path;
import java.util.Map;

@Command(
        name = "forecast",
        mixinStandardHelpOptions = true,
        description = "Inspect and manage external-arrival forecasting.",
        subcommands = ForecastCommand.TraceCommand.class
)
public class ForecastCommand {
    @ParentCommand
    public RootCommand root;

    @Command(name = "trace", mixinStandardHelpOptions = true,
            description = "Inspect or replace the external-arrival forecast trace.",
            subcommands = {TraceCommand.GetCommand.class, TraceCommand.ReplaceCommand.class})
    public static class TraceCommand {
        @ParentCommand
        ForecastCommand parent;

        @Command(name = "get", mixinStandardHelpOptions = true,
                description = "Get the installed forecast trace summary.")
        public static class GetCommand implements Runnable {
            @ParentCommand
            TraceCommand parent;

            @Override
            public void run() {
                try {
                    System.out.println(parent.parent.root.controlPlaneClient()
                            .getJson("v1/admin/forecasting/trace").toPrettyString());
                } catch (ControlPlaneHttpException e) {
                    if (e.getStatus() == 404) {
                        throw new IllegalArgumentException(
                                "Forecast trace is unavailable (the forecasting admin API may be disabled).", e);
                    }
                    throw e;
                }
            }
        }

        @Command(name = "replace", mixinStandardHelpOptions = true,
                description = "Replace the forecast trace from a JSON file.")
        public static class ReplaceCommand implements Runnable {
            @ParentCommand
            TraceCommand parent;

            @Option(names = "--revision", required = true,
                    description = "Expected current trace revision (zero before the first upload).")
            long revision;

            @Parameters(index = "0", paramLabel = "FILE", description = "Path to the version 1 trace JSON file.")
            Path file;

            @Override
            public void run() {
                if (revision < 0) {
                    throw new IllegalArgumentException("--revision must be zero or greater");
                }
                JsonNode trace = JsonInput.read("@" + file.toAbsolutePath());
                if (trace == null || !trace.isObject()) {
                    throw new IllegalArgumentException("Expected a JSON trace object");
                }
                JsonNode result = parent.parent.root.controlPlaneClient().sendJson(
                        "PUT", "v1/admin/forecasting/trace", trace, Map.of("If-Match", Long.toString(revision)));
                System.out.println(result.toPrettyString());
            }
        }
    }
}
