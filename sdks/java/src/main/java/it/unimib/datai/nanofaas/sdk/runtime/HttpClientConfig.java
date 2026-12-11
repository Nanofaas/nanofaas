package it.unimib.datai.nanofaas.sdk.runtime;

import tools.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.ImportRuntimeHints;

/**
 * Supplies the runtime's JSON mapper when the host application does not define one.
 *
 * <p>Warm invocations answer over HTTP only, so the runtime owns no outbound client.</p>
 */
@Configuration
@ImportRuntimeHints(NanofaasRuntimeHints.class)
public class HttpClientConfig {

    @Bean
    @ConditionalOnMissingBean
    public ObjectMapper objectMapper() {
        return new ObjectMapper();
    }
}
