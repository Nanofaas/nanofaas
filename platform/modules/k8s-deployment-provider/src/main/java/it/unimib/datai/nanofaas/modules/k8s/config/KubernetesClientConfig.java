package it.unimib.datai.nanofaas.modules.k8s.config;

import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.http.HttpClient;
import io.fabric8.kubernetes.client.impl.KubernetesClientImpl;
import io.fabric8.kubernetes.client.jdkhttp.JdkHttpClientFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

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
        HttpClient httpClient = new JdkHttpClientFactory().newBuilder(config)
                .addOrReplaceInterceptor(RetryAfterInterceptor.NAME,
                        new RetryAfterInterceptor(config.getRequestTimeout()))
                .build();
        return new KubernetesClientImpl(httpClient, config);
    }
}
