package it.unimib.datai.nanofaas.modules.k8s.config;

import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.OAuthTokenProvider;
import io.fabric8.kubernetes.client.internal.SSLUtils;
import io.fabric8.kubernetes.client.utils.OpenIDConnectionUtils;
import io.fabric8.kubernetes.client.utils.Serialization;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLContext;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Supplies the token of a kubeconfig {@code oidc} auth provider in place of Fabric8 8.0.0, whose
 * expiry check reads the JWT payload as standard Base64 and {@code exp} as an int, so it refreshes
 * tokens that are not expired (#306), and whose refresh decodes a null certificate authority when
 * none is configured, so it fails before sending anything (#307). The flow is Fabric8's: the
 * provider's id token while it is valid, otherwise a refresh through the issuer's token endpoint,
 * persisted to the kubeconfig as Fabric8 persists it.
 */
final class OidcTokenProvider implements OAuthTokenProvider {
    private static final Logger log = LoggerFactory.getLogger(OidcTokenProvider.class);
    private static final long EARLY_REFRESH_SECONDS = 10;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private final Config config;

    private OidcTokenProvider(Config config) {
        this.config = config;
    }

    static void install(Config config) {
        var provider = config.getAuthProvider();
        if (config.getOauthTokenProvider() == null && provider != null && provider.getConfig() != null
                && "oidc".equalsIgnoreCase(provider.getName())) {
            config.setOauthTokenProvider(new OidcTokenProvider(config));
        }
    }

    @Override
    public synchronized String getToken() {
        Map<String, String> auth = config.getAuthProvider().getConfig();
        if (!expired(auth.get("id-token"), System.currentTimeMillis()) || auth.get("refresh-token") == null) {
            return config.getAutoOAuthToken();
        }
        try {
            refresh(auth);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            // Only the type: a response or parser message can quote a token.
            log.warn("oidc: token refresh failed: {}", e.getClass().getSimpleName());
        }
        return config.getAutoOAuthToken();
    }

    /** Whether a JWT's {@code exp} is less than ten seconds away; anything unreadable is expired. */
    static boolean expired(String jwt, long nowMillis) {
        String[] parts = jwt == null ? new String[0] : jwt.split("\\.", -1);
        if (parts.length != 3) return true;
        try {
            // Base64URL per RFC 7519; standard Base64 is accepted as Fabric8 accepted it.
            byte[] payload = Base64.getUrlDecoder().decode(parts[1].replace('+', '-').replace('/', '_'));
            Map<?, ?> claims = Serialization.unmarshal(new String(payload, StandardCharsets.UTF_8), Map.class);
            // A NumericDate is any JSON number of seconds, not an int.
            if (!(claims.get("exp") instanceof Number exp)) return true;
            return exp.doubleValue() - EARLY_REFRESH_SECONDS < nowMillis / 1000.0;
        } catch (RuntimeException e) {
            return true;
        }
    }

    private void refresh(Map<String, String> auth) throws Exception {
        HttpClient.Builder builder = HttpClient.newBuilder().connectTimeout(TIMEOUT);
        String authority = certificateAuthority(auth);
        if (authority != null) {
            // A supplied bundle is used, and one that does not parse fails the refresh.
            String pem = new String(Base64.getDecoder().decode(authority), StandardCharsets.UTF_8);
            SSLContext tls = SSLContext.getInstance("TLS");
            tls.init(null, SSLUtils.trustManagers(pem, null, false, null, null), null);
            builder.sslContext(tls);
        }
        // With no authority anywhere, the client's default trust applies, as for any HTTPS request.
        try (HttpClient http = builder.build()) {
            String issuer = auth.get("idp-issuer-url");
            String discovery = get(http, URI.create(issuer.replaceAll("/+$", "") + "/.well-known/openid-configuration"));
            String endpoint = (String) Serialization.unmarshal(discovery, Map.class).get("token_endpoint");
            String clientId = auth.get("client-id");
            String secret = auth.getOrDefault("client-secret", "");
            Map<String, String> form = new LinkedHashMap<>();
            form.put("refresh_token", auth.get("refresh-token"));
            form.put("grant_type", "refresh_token");
            form.put("client_id", clientId);
            form.put("client_secret", secret);
            String body = form.entrySet().stream()
                    .map(e -> e.getKey() + "=" + URLEncoder.encode(e.getValue() == null ? "" : e.getValue(), StandardCharsets.UTF_8))
                    .collect(Collectors.joining("&"));
            var response = http.send(HttpRequest.newBuilder(URI.create(endpoint)).timeout(TIMEOUT)
                    .header("Authorization", "Basic " + Base64.getEncoder().encodeToString(
                            (clientId + ':' + secret).getBytes(StandardCharsets.UTF_8)))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) throw new IllegalStateException("token endpoint " + response.statusCode());
            var token = Serialization.unmarshal(response.body(), OpenIDConnectionUtils.OAuthToken.class);
            Map<?, ?> fields = Serialization.unmarshal(response.body(), Map.class);
            if (!(fields.get("id_token") instanceof String idToken) || idToken.isEmpty()) {
                log.warn("oidc: token response did not contain an id_token");
                return;
            }
            OpenIDConnectionUtils.persistOAuthToken(config, token, null);
            config.setAutoOAuthToken(idToken);
        }
    }

    private String certificateAuthority(Map<String, String> auth) throws Exception {
        String own = auth.get("idp-certificate-authority-data");
        if (own != null) return own;
        if (config.getCaCertData() != null && !config.getCaCertData().isEmpty()) return config.getCaCertData();
        if (config.getCaCertFile() != null) {
            return Base64.getEncoder().encodeToString(Files.readAllBytes(Path.of(config.getCaCertFile())));
        }
        return null;
    }

    private static String get(HttpClient http, URI uri) throws Exception {
        var response = http.send(HttpRequest.newBuilder(uri).timeout(TIMEOUT).GET().build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() / 100 != 2) throw new IllegalStateException("discovery " + response.statusCode());
        return response.body();
    }
}
