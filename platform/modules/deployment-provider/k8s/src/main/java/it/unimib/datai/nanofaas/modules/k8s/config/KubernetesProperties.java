package it.unimib.datai.nanofaas.modules.k8s.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

@ConfigurationProperties(prefix = "nanofaas.k8s")
public record KubernetesProperties(
        String namespace,
        String imagePullPolicy
) {
    public KubernetesProperties(String namespace) {
        this(namespace, null);
    }

    @ConstructorBinding
    public KubernetesProperties {
        if (imagePullPolicy == null || imagePullPolicy.isBlank()) {
            imagePullPolicy = "Always";
        }
        if (!java.util.Set.of("Always", "IfNotPresent", "Never").contains(imagePullPolicy)) {
            throw new IllegalArgumentException("nanofaas.k8s.image-pull-policy must be Always, IfNotPresent or Never, got "
                    + imagePullPolicy);
        }
    }
}
