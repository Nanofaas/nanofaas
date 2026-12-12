package it.unimib.datai.nanofaas.cli.commands.p2p;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.unimib.datai.nanofaas.cli.commands.RootCommand;
import it.unimib.datai.nanofaas.cli.http.ControlPlaneClient;
import it.unimib.datai.nanofaas.cli.http.ControlPlaneHttpException;
import picocli.CommandLine.Command;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParentCommand;

@Command(name = "p2p", mixinStandardHelpOptions = true,
        description = "Inspect and manage peer-to-peer discovery.",
        subcommands = {
                P2pCommand.PeersCommand.class,
                P2pCommand.StateCommand.class,
                P2pCommand.InformationCommand.class,
                P2pCommand.ConfigCommand.class,
                P2pCommand.OverridesCommand.class
        })
public class P2pCommand {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String BASE = "v1/admin/p2p/";

    @ParentCommand
    public RootCommand root;

    @Command(name = "peers", mixinStandardHelpOptions = true,
            description = "List peers and change a peer's mode.",
            subcommands = {PeersCommand.ListCommand.class, PeersCommand.ModeCommand.class})
    public static class PeersCommand {
        @ParentCommand
        P2pCommand parent;

        @Command(name = "list", mixinStandardHelpOptions = true, description = "List known peers.")
        public static class ListCommand implements Runnable {
            @ParentCommand
            PeersCommand parent;

            @Override
            public void run() {
                parent.parent.print("GET", BASE + "peers", null);
            }
        }

        @Command(name = "mode", mixinStandardHelpOptions = true, description = "Set a peer's mode.")
        public static class ModeCommand implements Runnable {
            @ParentCommand
            PeersCommand parent;

            @Parameters(index = "0", description = "Peer ID.")
            String id;

            @Parameters(index = "1", description = "AUTO, FORCE_ACTIVE, or EXCLUDED.")
            PeerMode mode;

            @Override
            public void run() {
                ObjectNode body = JSON.createObjectNode().put("mode", mode.name());
                String path = BASE + "peers/" + ControlPlaneClient.encodePathSegment(id);
                parent.parent.print("PUT", path, body);
            }
        }
    }

    @Command(name = "state", mixinStandardHelpOptions = true,
            description = "Read or change local P2P participation.",
            subcommands = {StateCommand.GetCommand.class, StateCommand.SetCommand.class})
    public static class StateCommand {
        @ParentCommand
        P2pCommand parent;

        @Command(name = "get", mixinStandardHelpOptions = true, description = "Get participation state.")
        public static class GetCommand implements Runnable {
            @ParentCommand
            StateCommand parent;

            @Override
            public void run() {
                parent.parent.print("GET", BASE + "state", null);
            }
        }

        @Command(name = "set", mixinStandardHelpOptions = true, description = "Set participation state.")
        public static class SetCommand implements Runnable {
            @ParentCommand
            StateCommand parent;

            @Parameters(index = "0", description = "ACTIVE, ISOLATED, or LEFT.")
            ParticipationState state;

            @Override
            public void run() {
                ObjectNode body = JSON.createObjectNode().put("state", state.name());
                parent.parent.print("PUT", BASE + "state", body);
            }
        }
    }

    @Command(name = "information", aliases = {"info"}, mixinStandardHelpOptions = true,
            description = "Read local or neighbor information.",
            subcommands = InformationCommand.PeerCommand.class)
    public static class InformationCommand implements Runnable {
        @ParentCommand
        P2pCommand parent;

        @Override
        public void run() {
            parent.print("GET", BASE + "information", null);
        }

        @Command(name = "peer", mixinStandardHelpOptions = true,
                description = "Read information received from a known peer.")
        public static class PeerCommand implements Runnable {
            @ParentCommand
            InformationCommand parent;

            @Parameters(index = "0", description = "Peer ID.")
            String id;

            @Override
            public void run() {
                String path = BASE + "peers/" + ControlPlaneClient.encodePathSegment(id) + "/information";
                parent.parent.print("GET", path, null);
            }
        }
    }

    @Command(name = "config", mixinStandardHelpOptions = true,
            description = "Read or patch neighbor-selection settings.",
            subcommands = {ConfigCommand.GetCommand.class, ConfigCommand.PatchCommand.class})
    public static class ConfigCommand {
        @ParentCommand
        P2pCommand parent;

        @Command(name = "get", mixinStandardHelpOptions = true, description = "Get effective settings and overrides.")
        public static class GetCommand implements Runnable {
            @ParentCommand
            ConfigCommand parent;

            @Override
            public void run() {
                parent.parent.print("GET", BASE + "config", null);
            }
        }

        @Command(name = "patch", mixinStandardHelpOptions = true, description = "Patch settings with a JSON object.")
        public static class PatchCommand implements Runnable {
            @ParentCommand
            ConfigCommand parent;

            @Parameters(index = "0", description = "JSON object with config fields.")
            String json;

            @Override
            public void run() {
                JsonNode body = parseObject(json);
                parent.parent.print("PATCH", BASE + "config", body);
            }
        }
    }

    @Command(name = "overrides", mixinStandardHelpOptions = true,
            description = "Clear runtime settings and peer-mode overrides.",
            subcommands = OverridesCommand.ClearCommand.class)
    public static class OverridesCommand {
        @ParentCommand
        P2pCommand parent;

        @Command(name = "clear", mixinStandardHelpOptions = true, description = "Clear all runtime overrides.")
        public static class ClearCommand implements Runnable {
            @ParentCommand
            OverridesCommand parent;

            @Override
            public void run() {
                parent.parent.print("DELETE", BASE + "overrides", null);
            }
        }
    }

    private void print(String method, String path, JsonNode body) {
        try {
            ControlPlaneClient client = root.controlPlaneClient();
            JsonNode result = "GET".equals(method) ? client.getJson(path) : client.sendJson(method, path, body);
            System.out.println(result.toPrettyString());
        } catch (ControlPlaneHttpException e) {
            if (e.getStatus() == 404) {
                throw new IllegalArgumentException("P2P admin API is disabled or the requested peer is unknown.", e);
            }
            throw e;
        }
    }

    private static JsonNode parseObject(String json) {
        try {
            JsonNode value = JSON.readTree(json);
            if (value == null || !value.isObject()) {
                throw new IllegalArgumentException("Config patch must be a JSON object.");
            }
            return value;
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Config patch must be valid JSON.", e);
        }
    }

    private enum ParticipationState { ACTIVE, ISOLATED, LEFT }
    private enum PeerMode { AUTO, FORCE_ACTIVE, EXCLUDED }
}
