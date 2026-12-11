package it.unimib.datai.nanofaas.modules.k8s.config;

import com.sun.net.httpserver.HttpServer;
import io.fabric8.kubernetes.client.KubernetesClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #306 and #307: the production client's OIDC credentials. The API answers its first request 401,
 * which is what makes Fabric8 consult the token's expiry and refresh it.
 */
class OidcTokenProviderTest {
    private static final String FUTURE_WIDE = jwt("{\"exp\":4102444800}");
    private static final String FUTURE_URL_SAFE = jwt("{\"exp\":1893456000,\"x\":\"?\"}");
    private static final String PAST = jwt("{\"exp\":946684800}");
    private static final String REFRESHED = jwt("{\"exp\":4102444800,\"n\":1}");

    @TempDir
    Path dir;

    private final List<String> presented = new CopyOnWriteArrayList<>();
    private final AtomicInteger issuerRequests = new AtomicInteger();
    private HttpServer api;
    private HttpServer issuer;
    private volatile String accepted;

    @BeforeEach
    void servers() throws Exception {
        api = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        api.createContext("/", exchange -> {
            String auth = String.valueOf(exchange.getRequestHeaders().getFirst("Authorization"));
            presented.add(auth);
            boolean ok = presented.size() > 1 && auth.equals("Bearer " + accepted);
            byte[] body = (ok ? "{\"kind\":\"PodList\",\"apiVersion\":\"v1\",\"metadata\":{},\"items\":[]}"
                    : "{\"kind\":\"Status\",\"apiVersion\":\"v1\",\"status\":\"Failure\",\"code\":401}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(ok ? 200 : 401, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        api.start();
        issuer = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        issuer.createContext("/", exchange -> {
            issuerRequests.incrementAndGet();
            String base = "http://127.0.0.1:" + issuer.getAddress().getPort();
            String body = exchange.getRequestURI().getPath().endsWith("openid-configuration")
                    ? "{\"token_endpoint\":\"" + base + "/token\"}"
                    : "{\"id_token\":\"" + REFRESHED + "\",\"refresh_token\":\"refresh-2\"}";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        issuer.start();
        System.setProperty("kubernetes.auth.tryServiceAccount", "false");
    }

    @AfterEach
    void stop() {
        api.stop(0);
        issuer.stop(0);
        System.clearProperty("kubeconfig");
        System.clearProperty("kubernetes.auth.tryServiceAccount");
    }

    /** #306: an exp beyond Integer range is a future expiry, not a reason to refresh. */
    @Test
    void aWideExpIsNotExpired() throws Exception {
        assertNoRefreshFor(FUTURE_WIDE);
    }

    /** #306: the payload is Base64URL, which may contain '_'. */
    @Test
    void aBase64UrlPayloadIsNotExpired() throws Exception {
        assertThat(FUTURE_URL_SAFE.split("\\.")[1]).contains("_");
        assertNoRefreshFor(FUTURE_URL_SAFE);
    }

    /** #306: the issue's table, with the ten-second early refresh kept. */
    @Test
    void expiryFollowsTheExpClaim() {
        long now = 1_800_000_000_000L;
        assertThat(OidcTokenProvider.expired(jwt("{\"exp\":1893456000}"), now)).isFalse();
        assertThat(OidcTokenProvider.expired(FUTURE_WIDE, now)).isFalse();
        assertThat(OidcTokenProvider.expired(FUTURE_URL_SAFE, now)).isFalse();
        assertThat(OidcTokenProvider.expired(PAST, now)).isTrue();
        assertThat(OidcTokenProvider.expired(jwt("{\"exp\":1800000005}"), now)).isTrue();
        assertThat(OidcTokenProvider.expired(jwt("{\"exp\":\"soon\"}"), now)).isTrue();
        assertThat(OidcTokenProvider.expired("not-a-jwt", now)).isTrue();
    }

    /** #307: with no CA configured anywhere, refresh uses the client's default trust. */
    @Test
    void anExpiredTokenRefreshesWithoutAnyCertificateAuthority() throws Exception {
        accepted = REFRESHED;
        list(kubeconfig(PAST));

        assertThat(issuerRequests.get()).isEqualTo(2);
        assertThat(presented.getLast()).isEqualTo("Bearer " + REFRESHED);
    }

    private void assertNoRefreshFor(String idToken) throws Exception {
        accepted = idToken;
        list(kubeconfig(idToken));

        assertThat(issuerRequests.get()).as("requests to the OIDC issuer").isZero();
        assertThat(presented).isNotEmpty().allMatch(("Bearer " + idToken)::equals);
    }

    private void list(Path kubeconfig) {
        System.setProperty("kubeconfig", kubeconfig.toString());
        try (KubernetesClient client = new KubernetesClientConfig().kubernetesClient()) {
            client.pods().inNamespace("functions").list();
        }
    }

    private Path kubeconfig(String idToken) throws Exception {
        return Files.writeString(dir.resolve("kubeconfig"), """
                apiVersion: v1
                kind: Config
                clusters: [{name: c, cluster: {server: "http://127.0.0.1:%d"}}]
                users: [{name: u, user: {auth-provider: {name: oidc, config: {id-token: "%s", refresh-token: refresh-1, client-id: nanofaas, client-secret: secret, idp-issuer-url: "http://127.0.0.1:%d"}}}}]
                contexts: [{name: ctx, context: {cluster: c, user: u, namespace: functions}}]
                current-context: ctx
                """.formatted(api.getAddress().getPort(), idToken, issuer.getAddress().getPort()));
    }

    private static String jwt(String payload) {
        return "e30." + Base64.getUrlEncoder().withoutPadding().encodeToString(payload.getBytes(StandardCharsets.UTF_8)) + ".eA";
    }
}
