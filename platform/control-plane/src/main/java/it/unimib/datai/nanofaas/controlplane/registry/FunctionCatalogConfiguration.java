package it.unimib.datai.nanofaas.controlplane.registry;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class FunctionCatalogConfiguration {
    @Bean
    FunctionRegistry functionRegistry(FunctionCatalog catalog) {
        return new FunctionRegistry(catalog);
    }
}
