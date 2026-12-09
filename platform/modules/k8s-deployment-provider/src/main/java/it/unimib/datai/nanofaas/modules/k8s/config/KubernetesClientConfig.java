package it.unimib.datai.nanofaas.modules.k8s.config;

import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.http.HttpClient;
import io.fabric8.kubernetes.client.impl.KubernetesClientImpl;
import io.fabric8.kubernetes.client.internal.CertUtils;
import io.fabric8.kubernetes.client.jdkhttp.JdkHttpClientFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;

@Configuration
public class KubernetesClientConfig {

    /**
     * fabric8's own configuration: a kubeconfig outside a cluster, the pod's service account inside
     * one. There it verifies the API server against the service account's CA, and when a request
     * is refused with a 401 it reads the token file again, which the kubelet rotates.
     * KubernetesClientImpl directly, not KubernetesClientBuilder, which finds it reflectively.
     */
    @Bean
    public KubernetesClient kubernetesClient() {
        Config config = Config.autoConfigure(null);
        ExecCommandPath.repair(config, System.getenv("PATH"));
        OidcTokenProvider.install(config);
        return kubernetesClient(config);
    }

    static KubernetesClient kubernetesClient(Config config) {
        requireCertificateInConfiguredCa(config);
        HttpClient httpClient = new JdkHttpClientFactory().newBuilder(config)
                .addOrReplaceInterceptor(RetryAfterInterceptor.NAME,
                        new RetryAfterInterceptor(config.getRequestTimeout()))
                .build();
        return new KubernetesClientImpl(httpClient, config);
    }

    /**
     * Fabric8 8.0.0 merges a configured CA into the JDK's default roots and silently skips one that
     * holds no certificate (empty, arbitrary text, a PEM block of invalid DER), so the cluster is
     * then verified against the public roots alone (#302). An explicitly configured CA that yields
     * no certificate is refused here instead. Ignored when TLS verification is off, as Fabric8 does.
     */
    private static void requireCertificateInConfiguredCa(Config config) {
        String file = config.getCaCertFile();
        String data = config.getCaCertData();
        if (Boolean.TRUE.equals(config.isTrustCerts()) || (isBlank(file) && isBlank(data))) {
            return;
        }
        String source = isBlank(data) ? "CA file " + file : "inline CA data";
        try (var pem = CertUtils.getInputStreamFromDataOrFile(isBlank(data) ? null : data, file)) {
            if (CertificateFactory.getInstance("X.509").generateCertificates(pem).isEmpty()) {
                throw new IllegalStateException("Kubernetes " + source + " contains no certificate");
            }
        } catch (IOException | CertificateException | IllegalArgumentException e) {
            throw new IllegalStateException("Kubernetes " + source + " is not a readable certificate bundle", e);
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
