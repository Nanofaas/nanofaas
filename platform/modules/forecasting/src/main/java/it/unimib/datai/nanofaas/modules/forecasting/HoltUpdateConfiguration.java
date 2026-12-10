package it.unimib.datai.nanofaas.modules.forecasting;

import it.unimib.datai.nanofaas.forecastingapi.HoltUpdate;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;

/**
 * Publishes the Holt update whenever the module is selected, independent of
 * {@code nanofaas.forecasting.enabled}: concurrency control uses it without the forecast service.
 */
@AutoConfiguration
public class HoltUpdateConfiguration {
    @Bean
    @ConditionalOnMissingBean
    HoltUpdate holtUpdate() {
        return new DampedHoltUpdate();
    }
}
