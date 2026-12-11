package it.unimib.datai.nanofaas.modules.k8s.imagevalidation;

import it.unimib.datai.nanofaas.modules.k8s.config.KubernetesProperties;
import it.unimib.datai.nanofaas.deploymentproviderapi.ImageValidator;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Fallback;

import static org.assertj.core.api.Assertions.assertThat;

class KubernetesImageValidatorLegacyConfigurationTest {
    /** Stands in for the core fallback, which this module cannot see. */
    private static final ImageValidator CORE_FALLBACK = _ -> { };

    @Test
    void moduleBeanOverridesCoreDefaultWhenKubernetesPropertiesPresent() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            TestPropertyValues.of("nanofaas.deployment.default-backend=k8s").applyTo(context);
            context.registerBean(KubernetesProperties.class, () -> new KubernetesProperties("nanofaas", null));
            context.register(DefaultImageValidatorConfiguration.class, KubernetesImageValidatorConfiguration.class);
            context.refresh();

            ImageValidator imageValidator = context.getBean(ImageValidator.class);
            assertThat(imageValidator).isInstanceOf(KubernetesImageValidator.class);
            assertThat(context.getBeansOfType(ImageValidator.class)).containsKey("moduleImageValidator");
        }
    }

    @Test
    void moduleBeanIsNotCreatedForAnotherBackend() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            TestPropertyValues.of("nanofaas.deployment.default-backend=container-local").applyTo(context);
            context.register(DefaultImageValidatorConfiguration.class, KubernetesImageValidatorConfiguration.class);
            context.refresh();

            assertThat(context.getBean(ImageValidator.class)).isSameAs(CORE_FALLBACK);
            assertThat(context.getBeansOfType(KubernetesImageValidator.class)).isEmpty();
        }
    }

    @Configuration
    static class DefaultImageValidatorConfiguration {
        @Bean
        @Fallback
        @ConditionalOnMissingBean(ImageValidator.class)
        ImageValidator imageValidator() {
            return CORE_FALLBACK;
        }
    }
}
