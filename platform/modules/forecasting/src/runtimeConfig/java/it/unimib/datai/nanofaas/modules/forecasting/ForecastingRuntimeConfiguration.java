package it.unimib.datai.nanofaas.modules.forecasting;

import it.unimib.datai.nanofaas.forecastingapi.HoltForecastAlgorithm;
import it.unimib.datai.nanofaas.runtimeconfigapi.RuntimeConfigExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;

@AutoConfiguration(after = ForecastingConfiguration.class)
@ConditionalOnProperty(prefix = "nanofaas.forecasting", name = "enabled", havingValue = "true")
public class ForecastingRuntimeConfiguration {
    /** Served by the runtime-config module's admin API when that module is built in. */
    @Bean RuntimeConfigExtension forecastingRuntimeConfigExtension(ForecastingProperties props, ForecastSelection selection, ObjectProvider<HoltForecastAlgorithm> algorithms) {
        return new ForecastingRuntimeConfigExtension(selection, props.history(), algorithms.getIfAvailable() != null);
    }
}
