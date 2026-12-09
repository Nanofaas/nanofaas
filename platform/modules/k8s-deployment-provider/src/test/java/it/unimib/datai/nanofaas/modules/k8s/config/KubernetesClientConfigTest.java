package it.unimib.datai.nanofaas.modules.k8s.config;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.impl.KubernetesClientImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertPathBuilderException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class KubernetesClientConfigTest {

    @TempDir
    Path tempDir;

    private HttpsServer apiServer;
    private volatile String acceptedToken = "token-1";
    private final List<String> presentedTokens = new CopyOnWriteArrayList<>();
    private final Map<String, String> savedProperties = new HashMap<>();

    /** #302: a configured CA with no certificate in it is a configuration error, not the JDK roots. */
    @Test
    void aConfiguredCaWithoutACertificateIsRefused() throws Exception {
        for (String contents : List.of("", "not a certificate",
                "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n")) {
            Path ca = Files.writeString(tempDir.resolve("ca-" + contents.length() + ".crt"), contents);
            var config = new io.fabric8.kubernetes.client.ConfigBuilder(io.fabric8.kubernetes.client.Config.empty())
                    .withMasterUrl("https://127.0.0.1:6443")
                    .withCaCertFile(ca.toString())
                    .build();

            assertThatThrownBy(() -> KubernetesClientConfig.kubernetesClient(config).close())
                    .as("CA contents %s", contents)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(ca.toString());
        }
    }

    /** The JDK client, not Vert.x: no second Netty stack beside reactor-netty, no Vert.x threads. */
    @Test
    void kubernetesClient_usesTheJdkHttpClient() {
        try (KubernetesClient client = new KubernetesClientConfig().kubernetesClient()) {
            assertThat(((KubernetesClientImpl) client).getHttpClient().getClass().getName())
                    .startsWith("io.fabric8.kubernetes.client.jdkhttp.");
        }
    }

    @Test
    void inCluster_takesTheNamespaceFromTheServiceAccount() throws Exception {
        inPodWithServiceAccount("server-ca.crt");

        try (KubernetesClient client = new KubernetesClientConfig().kubernetesClient()) {
            assertThat(client.getNamespace()).isEqualTo("functions");
            assertThat(client.getMasterUrl().toString()).endsWith(":" + apiServer.getAddress().getPort() + "/");
        }
    }

    /** An API server the service account's CA did not certify never sees the token. */
    @Test
    void inCluster_refusesAnApiServerTheServiceAccountCaDidNotCertify() throws Exception {
        inPodWithServiceAccount("other-ca.crt");

        try (KubernetesClient client = new KubernetesClientConfig().kubernetesClient()) {
            assertThatThrownBy(() -> client.pods().inNamespace("functions").list())
                    .isInstanceOf(KubernetesClientException.class)
                    .hasRootCauseInstanceOf(CertPathBuilderException.class);
        }
        assertThat(presentedTokens).isEmpty();
    }

    /** The kubelet rotates the projected token; the client must not keep presenting the first one. */
    @Test
    void inCluster_presentsTheRotatedTokenOnceTheOldOneIsRefused() throws Exception {
        Path token = inPodWithServiceAccount("server-ca.crt");

        try (KubernetesClient client = new KubernetesClientConfig().kubernetesClient()) {
            client.pods().inNamespace("functions").list();
            Files.writeString(token, "token-2");
            acceptedToken = "token-2";

            client.pods().inNamespace("functions").list();
        }
        assertThat(presentedTokens).containsExactly("Bearer token-1", "Bearer token-1", "Bearer token-2");
    }

    @BeforeEach
    void startApiServer() throws Exception {
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        try (InputStream in = getClass().getResourceAsStream("/fake-api-server/server.p12")) {
            keyStore.load(in, "changeit".toCharArray());
        }
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(keyStore, "changeit".toCharArray());
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(keys.getKeyManagers(), null, null);

        apiServer = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        apiServer.setHttpsConfigurator(new HttpsConfigurator(tls));
        apiServer.createContext("/", exchange -> {
            String authorization = String.valueOf(exchange.getRequestHeaders().getFirst("Authorization"));
            presentedTokens.add(authorization);
            boolean accepted = authorization.equals("Bearer " + acceptedToken);
            byte[] body = (accepted
                    ? "{\"kind\":\"PodList\",\"apiVersion\":\"v1\",\"metadata\":{},\"items\":[]}"
                    : "{\"kind\":\"Status\",\"apiVersion\":\"v1\",\"status\":\"Failure\",\"code\":401}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(accepted ? 200 : 401, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        apiServer.start();
    }

    @AfterEach
    void stopApiServerAndRestoreProperties() {
        apiServer.stop(0);
        savedProperties.forEach((key, value) -> {
            if (value == null) System.clearProperty(key);
            else System.setProperty(key, value);
        });
    }

    /**
     * What a pod gives fabric8: the service's host and port, and the service account's token,
     * namespace and CA. fabric8 reads each from a system property before the environment and the
     * fixed /var/run/secrets paths, so the test points them at its own files.
     */
    private Path inPodWithServiceAccount(String caResource) throws Exception {
        Path token = Files.writeString(tempDir.resolve("token"), "token-1");
        Path namespace = Files.writeString(tempDir.resolve("namespace"), "functions");
        Path ca = tempDir.resolve("ca.crt");
        try (InputStream in = getClass().getResourceAsStream("/fake-api-server/" + caResource)) {
            Files.copy(in, ca);
        }
        setProperty("kubeconfig", tempDir.resolve("no-kubeconfig").toString());
        setProperty("kubernetes.auth.tryKubeConfig", "false");
        setProperty("KUBERNETES_SERVICE_HOST", apiServer.getAddress().getAddress().getHostAddress());
        setProperty("KUBERNETES_SERVICE_PORT", String.valueOf(apiServer.getAddress().getPort()));
        setProperty("kubernetes.auth.serviceAccount.token", token.toString());
        setProperty("kubenamespace", namespace.toString());
        setProperty("kubernetes.certs.ca.file", ca.toString());
        // A refused handshake is not retried with backoff for seconds.
        setProperty("kubernetes.request.retry.backoffLimit", "0");
        return token;
    }

    private void setProperty(String key, String value) {
        savedProperties.putIfAbsent(key, System.getProperty(key));
        System.setProperty(key, value);
    }
}
