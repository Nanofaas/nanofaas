package it.unimib.datai.nanofaas.modules.offload;

import it.unimib.datai.nanofaas.offloadapi.OffloadGateway;
import it.unimib.datai.nanofaas.controlplaneapi.routing.OffloadMeters;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.web.reactive.function.client.WebClient;

@AutoConfiguration
@EnableConfigurationProperties(OffloadProperties.class)
public class OffloadConfiguration {
    private static final Logger log = LoggerFactory.getLogger(OffloadConfiguration.class);

    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingClass(
            "it.unimib.datai.nanofaas.modules.offload.OneShotConfiguration")
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
            prefix = "nanofaas.offload.one-shot", name = "enabled", havingValue = "true")
    static org.springframework.beans.factory.config.BeanFactoryPostProcessor missingOneShotSupport() {
        return beans -> {
            throw new IllegalStateException("One-shot offload requires forecasting "
                    + "(nanofaas.forecasting.enabled=true) and p2p-discovery in the recipe");
        };
    }

    @Bean
    OffloadGateway moduleOffloadGateway(OffloadProperties properties,
                                        ObjectProvider<WebClient> webClient,
                                        ObjectProvider<OffloadMeters> metrics,
                                        ObjectProvider<PlannedRouting> planned,
                                        @org.springframework.beans.factory.annotation.Value("${nanofaas.offload.one-shot.enabled:false}") boolean oneShotEnabled) {
        if (Boolean.TRUE.equals(properties.enabled()) && !properties.hasTarget()) {
            log.warn("Offload module loaded without nanofaas.offload.target-url; "
                    + "only functions declaring their own offload.targetUrl can offload");
        }
        var gateway=new DefaultOffloadGateway(properties,webClient::getObject,metrics.getObject());
        gateway.plannedRouting(oneShotEnabled?planned.getIfAvailable():null);return gateway;
    }
}
