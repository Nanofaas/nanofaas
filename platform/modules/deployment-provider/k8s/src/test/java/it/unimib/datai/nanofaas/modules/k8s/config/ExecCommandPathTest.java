package it.unimib.datai.nanofaas.modules.k8s.config;

import com.sun.net.httpserver.HttpServer;
import io.fabric8.kubernetes.client.KubernetesClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #351: a bare exec command must resolve to the first <em>executable</em> PATH entry. Fabric8
 * reads PATH from the environment, so the client is built in a child JVM with a controlled PATH.
 */
@DisabledOnOs(OS.WINDOWS)
class ExecCommandPathTest {
    private static final String HELPER = "nanofaas-exec-fixture";

    @TempDir
    Path dir;

    /** Child JVM: builds the production client and prints the Authorization it presents. */
    public static void main(String[] args) throws Exception {
        var seen = new ArrayList<String>();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            seen.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
            byte[] body = "{\"kind\":\"PodList\",\"apiVersion\":\"v1\",\"metadata\":{},\"items\":[]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        Files.writeString(Path.of(args[0]), Files.readString(Path.of(args[0]))
                .replace("SERVER", "http://127.0.0.1:" + server.getAddress().getPort()));
        System.setProperty("kubeconfig", args[0]);
        System.setProperty("kubernetes.auth.tryServiceAccount", "false");
        try (KubernetesClient client = new KubernetesClientConfig().kubernetesClient()) {
            client.pods().inNamespace("functions").list();
        } finally {
            server.stop(0);
        }
        System.out.println("AUTH=" + seen.getFirst());
    }

    private String presentedAuthorization(String path, Path kubeconfig) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        var process = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                ExecCommandPathTest.class.getName(), kubeconfig.toString())
                .redirectErrorStream(true);
        process.environment().clear();
        process.environment().put("PATH", path);
        process.environment().put("HOME", dir.toString());
        Process child = process.start();
        String output = new String(child.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(child.waitFor(60, TimeUnit.SECONDS)).isTrue();
        assertThat(child.exitValue()).withFailMessage(output).isZero();
        return output.lines().filter(line -> line.startsWith("AUTH=")).findFirst().orElseThrow().substring(5);
    }

    private Path helper(String directory, String permissions, String token) throws Exception {
        return helper(directory, permissions, token, "");
    }

    private Path helper(String directory, String permissions, String token, String before) throws Exception {
        Path parent = Files.createDirectories(dir.resolve(directory));
        Path file = Files.writeString(parent.resolve(HELPER), "#!/bin/sh\n" + before + "echo '{\"apiVersion\":\"client.authentication.k8s.io/v1\","
                + "\"kind\":\"ExecCredential\",\"status\":{\"token\":\"" + token + "\"}}'\n");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString(permissions));
        return parent;
    }

    private Path kubeconfig() throws Exception {
        return Files.writeString(dir.resolve("kubeconfig"), """
                apiVersion: v1
                kind: Config
                clusters: [{name: c, cluster: {server: SERVER}}]
                users: [{name: u, user: {token: inline-fallback, exec: {apiVersion: client.authentication.k8s.io/v1, command: %s, interactiveMode: Never}}}]
                contexts: [{name: ctx, context: {cluster: c, user: u, namespace: functions}}]
                current-context: ctx
                """.formatted(HELPER));
    }

    @Test
    void aNonExecutableEarlierPathEntryDoesNotHideTheExecutableHelper() throws Exception {
        Path unusable = helper("first", "rw-r--r--", "wrong");
        Path usable = helper("second", "rwxr-xr-x", "exec-token");
        String path = String.join(":", List.of(unusable.toString(), usable.toString(), "/usr/bin", "/bin"));

        assertThat(presentedAuthorization(path, kubeconfig())).isEqualTo("Bearer exec-token");
    }

    /** #305: the credential is stdout alone; a diagnostic on stderr must not hide it. */
    @Test
    void aDiagnosticOnStderrBeforeTheCredentialDoesNotHideIt() throws Exception {
        Path usable = helper("only", "rwxr-xr-x", "exec-token", "echo 'warning: cache is stale' >&2\n");
        String path = String.join(":", List.of(usable.toString(), "/usr/bin", "/bin"));

        assertThat(presentedAuthorization(path, kubeconfig())).isEqualTo("Bearer exec-token");
    }

    @Test
    void withNoStartableCandidateTheInlineFallbackIsKept() throws Exception {
        Path unusable = helper("only", "rw-r--r--", "wrong");
        String path = String.join(":", List.of(unusable.toString(), "/usr/bin", "/bin"));

        assertThat(presentedAuthorization(path, kubeconfig())).isEqualTo("Bearer inline-fallback");
    }
}
