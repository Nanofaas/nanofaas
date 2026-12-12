package it.unimib.datai.nanofaas.cli.commands.offload;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.unimib.datai.nanofaas.cli.commands.RootCommand;
import it.unimib.datai.nanofaas.cli.commands.invoke.InvokeCommand;
import it.unimib.datai.nanofaas.cli.http.ControlPlaneClient;
import it.unimib.datai.nanofaas.cli.http.ControlPlaneHttpException;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParentCommand;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

@Command(name = "offload", mixinStandardHelpOptions = true,
        description = "Inspect and manage one-shot offload.", subcommands = OffloadCommand.Session.class)
public class OffloadCommand {
    private static final String BASE = "v1/admin/offload/one-shot/";
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    @ParentCommand
    RootCommand root;

    public static void register(CommandLine root) {
        root.addSubcommand(new OffloadCommand());
        CommandLine command = root.getSubcommands().get("invoke");
        RoutingOptions options = new RoutingOptions();
        command.addMixin("offload-routing", options);
        InvokeCommand invoke = command.getCommand();
        invoke.onResponseHeaders(headers -> {
            if (options.showRouting) {
                for (String name : List.of("X-NanoFaaS-Execution-Node", "X-NanoFaaS-Offloaded",
                        "X-NanoFaaS-Terminal-Execution-Id")) {
                    headers.firstValue(name).ifPresent(value -> command.getErr().println(name + ": " + value));
                }
            }
        });
    }

    static class RoutingOptions {
        @Option(names = "--show-routing", description = "Print available offload routing headers on stderr.")
        boolean showRouting;
    }

    @Command(name = "status", mixinStandardHelpOptions = true, description = "Get one-shot offload status.")
    public void status() {
        try {
            print(root.controlPlaneClient().getJson(BASE + "status"));
        } catch (ControlPlaneHttpException e) {
            if (e.getStatus() == 404) {
                throw new IllegalArgumentException(
                        "One-shot offload status is unavailable (the offload admin API may be disabled).", e);
            }
            throw e;
        }
    }

    @Command(name = "events", mixinStandardHelpOptions = true, description = "Read a page of epoch events.")
    public void events(@Parameters(index = "0", paramLabel = "EPOCH") long epoch,
                       @Option(names = "--after", defaultValue = "0", description = "Exclusive cursor.") long after,
                       @Option(names = "--limit", defaultValue = "100", description = "Page size (1–1000).") int limit) {
        if (after < 0 || limit < 1 || limit > 1000) {
            throw new IllegalArgumentException("Expected --after >= 0 and --limit between 1 and 1000");
        }
        print(root.controlPlaneClient().getJson(BASE + epochPath(epoch) + "/events?after=" + after + "&limit=" + limit));
    }

    @Command(name = "config", mixinStandardHelpOptions = true, description = "Replace next-epoch configuration.")
    public void config(@Option(names = "--revision", required = true) long revision,
                       @Option(names = {"-f", "--file"}, required = true) Path file) throws IOException {
        print(upload("PUT", "config", document(file), Map.of("If-Match", revisionHeader(revision))));
    }

    @Command(name = "profile", mixinStandardHelpOptions = true, description = "Install a SHA-256 verified profile.")
    public void profile(@Parameters(index = "0", paramLabel = "ID") String id,
                        @Option(names = "--revision", required = true) long revision,
                        @Option(names = {"-f", "--file"}, required = true) Path file)
            throws IOException, NoSuchAlgorithmException {
        byte[] bytes = document(file);
        String digest = "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        print(upload("PUT", "profiles/" + segment(id), bytes,
                Map.of("If-Match", revisionHeader(revision), "X-Content-SHA256", digest)));
    }

    @Command(name = "clock-health", mixinStandardHelpOptions = true, description = "Report a measured clock sample.")
    public void clockHealth(@Option(names = {"-f", "--file"}, required = true) Path file) throws IOException {
        print(upload("PUT", "clock-health", document(file), Map.of()));
    }

    @Command(name = "prepare", mixinStandardHelpOptions = true, description = "Prepare a legacy v1 epoch.")
    public int prepare(@Parameters(index = "0", paramLabel = "EPOCH") long epoch,
                       @Option(names = {"-f", "--file"}, required = true) Path file) throws IOException {
        return activation(upload("POST", epochPath(epoch) + "/prepare", document(file), Map.of()));
    }

    @Command(name = "drain-and-release", mixinStandardHelpOptions = true,
            description = "Drain replicas and release ownership when commitments permit.")
    public int release() {
        JsonNode released = root.controlPlaneClient().sendJson("POST", BASE + "drain-and-release", null);
        print(released);
        return released.asBoolean() ? 0 : 1;
    }

    @Command(name = "session", mixinStandardHelpOptions = true, description = "Manage a logical v2 session.")
    public static class Session {
        @ParentCommand
        OffloadCommand parent;

        @Command(name = "start", mixinStandardHelpOptions = true, description = "Arm an automatic session.")
        public void start(@Parameters(index = "0", paramLabel = "ID") String id,
                          @Option(names = {"-f", "--file"}, required = true) Path file) throws IOException {
            print(parent.upload("POST", "sessions/" + segment(id) + "/start", document(file), Map.of()));
        }

        @Command(name = "prepare", mixinStandardHelpOptions = true, description = "Negotiate an epoch without activating it.")
        public int prepare(@Parameters(index = "0", paramLabel = "ID") String id,
                           @Parameters(index = "1", paramLabel = "EPOCH") long epoch,
                           @Option(names = {"-f", "--file"}, required = true) Path file) throws IOException {
            String path = "sessions/" + segment(id) + "/" + epochPath(epoch) + "/prepare";
            return activation(parent.upload("POST", path, document(file), Map.of()));
        }

        @Command(name = "activate", mixinStandardHelpOptions = true, description = "Activate a negotiated allocation.")
        public int activate(@Parameters(index = "0", paramLabel = "ID") String id,
                            @Parameters(index = "1", paramLabel = "EPOCH") long epoch) {
            String path = BASE + "sessions/" + segment(id) + "/" + epochPath(epoch) + "/activate";
            return activation(parent.root.controlPlaneClient().sendJson("POST", path, null));
        }
    }

    private JsonNode upload(String method, String path, byte[] bytes, Map<String, String> headers) {
        return root.controlPlaneClient().sendJsonBytes(method, BASE + path, bytes, headers);
    }

    private static String segment(String value) {
        if (value.isBlank() || value.length() > 256) throw new IllegalArgumentException("Expected an ID of 1–256 characters");
        return ControlPlaneClient.encodePathSegment(value);
    }

    private static String epochPath(long epoch) {
        if (epoch < 0) throw new IllegalArgumentException("Epoch must be non-negative");
        return "epochs/" + epoch;
    }

    private static String revisionHeader(long revision) {
        if (revision < 0) throw new IllegalArgumentException("Revision must be non-negative");
        return Long.toString(revision);
    }

    private static byte[] document(Path file) throws IOException {
        try (var stream = Files.newInputStream(file)) {
            byte[] bytes = stream.readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES) throw new IllegalArgumentException("JSON file exceeds 8 MiB");
            if (!JSON.readTree(bytes).isObject()) throw new IllegalArgumentException("Expected a JSON object");
            return bytes;
        }
    }

    private static int activation(JsonNode result) {
        print(result);
        return "FAILED".equals(result.path("status").asText()) ? 1 : 0;
    }

    @SuppressWarnings("java:S106")
    private static void print(JsonNode response) {
        System.out.println(response.toPrettyString());
    }
}
