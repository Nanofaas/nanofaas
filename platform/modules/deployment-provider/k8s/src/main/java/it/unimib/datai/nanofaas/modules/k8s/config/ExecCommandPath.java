package it.unimib.datai.nanofaas.modules.k8s.config;

import io.fabric8.kubernetes.api.model.ExecConfig;
import io.fabric8.kubernetes.api.model.NamedAuthInfo;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.internal.KubeConfigUtils;
import io.fabric8.kubernetes.client.utils.Serialization;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Runs the kubeconfig {@code exec} credential helper in place of Fabric8, which gets two things
 * wrong: it resolves a bare command to the first PATH entry that exists, even when that file is not
 * executable, where a shell (and kubectl) would skip it (#351); and it parses stdout merged with
 * stderr, so a diagnostic printed before the credential discards it (#305). Here the command is the
 * first executable candidate and only stdout is the credential. A bare command with no executable
 * candidate is left to Fabric8.
 */
final class ExecCommandPath {
    private static final Logger log = LoggerFactory.getLogger(ExecCommandPath.class);
    // ponytail: matches Fabric8's own one-minute exec refresh; honour ExecCredential expiry if a helper needs it.
    private static final Duration REUSE = Duration.ofMinutes(1);

    private ExecCommandPath() {}

    static void repair(Config config, String path) {
        var context = config.getCurrentContext();
        File kubeconfig = config.getFileWithAuthInfo();
        if (path == null || kubeconfig == null || context == null || context.getContext() == null) return;
        String user = context.getContext().getUser();
        var users = KubeConfigUtils.parseConfig(kubeconfig).getUsers();
        ExecConfig exec = users == null ? null : users.stream()
                .filter(u -> Objects.equals(u.getName(), user)).map(NamedAuthInfo::getUser)
                .filter(Objects::nonNull).map(auth -> auth.getExec()).filter(Objects::nonNull)
                .findFirst().orElse(null);
        if (exec == null || exec.getCommand() == null) return;
        File executable = null;
        if (exec.getCommand().contains(File.separator)) {
            // As Fabric8 does: a relative path is relative to the kubeconfig that names it.
            File command = new File(exec.getCommand());
            executable = command.isAbsolute() ? command : new File(kubeconfig.getAbsoluteFile().getParentFile(), exec.getCommand());
        } else {
            for (String dir : path.split(File.pathSeparator)) {
                File candidate = new File(dir + File.separator + exec.getCommand());
                if (candidate.isFile() && candidate.canExecute()) {
                    executable = candidate;
                    break;
                }
            }
            if (executable == null) return;
        }
        config.setOauthTokenProvider(new Provider(exec, executable, config.getAutoOAuthToken()));
    }

    private static final class Provider implements io.fabric8.kubernetes.client.OAuthTokenProvider {
        private final ExecConfig exec;
        private final File command;
        private final String fallback;
        private String token;
        private long fetchedNanos;

        Provider(ExecConfig exec, File command, String fallback) {
            this.exec = exec;
            this.command = command;
            this.fallback = fallback;
        }

        @Override
        public synchronized String getToken() {
            if (token == null || System.nanoTime() - fetchedNanos >= REUSE.toNanos()) {
                String fresh = run();
                token = fresh != null ? fresh : fallback;
                fetchedNanos = System.nanoTime();
            }
            return token;
        }

        private String run() {
            List<String> argv = new ArrayList<>();
            argv.add(command.getAbsolutePath());
            if (exec.getArgs() != null) argv.addAll(exec.getArgs());
            var builder = new ProcessBuilder(argv).redirectError(ProcessBuilder.Redirect.DISCARD);
            if (exec.getEnv() != null) exec.getEnv().forEach(v -> builder.environment().put(v.getName(), v.getValue()));
            try {
                Process process = builder.start();
                String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                if (process.waitFor() != 0) return null;
                var credential = Serialization.unmarshal(output, Config.ExecCredential.class);
                if (credential == null || !Objects.equals(exec.getApiVersion(), credential.apiVersion)
                        || credential.status == null) return null;
                return credential.status.token;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            } catch (IOException | RuntimeException e) {
                // Only the type: a parser message can quote the helper's output, which is a credential.
                log.warn("exec credential from {} failed: {}", command, e.getClass().getSimpleName());
                return null;
            }
        }
    }
}
