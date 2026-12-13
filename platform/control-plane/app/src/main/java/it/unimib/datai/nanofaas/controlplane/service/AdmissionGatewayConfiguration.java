package it.unimib.datai.nanofaas.controlplane.service;

import it.unimib.datai.nanofaas.controlplaneapi.service.AdmissionGateway;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class AdmissionGatewayConfiguration {
    @Bean
    @ConditionalOnMissingBean(AdmissionGateway.class)
    AdmissionGateway admissionGateway() {
        return DisabledAdmissionGateway.INSTANCE;
    }
}
