package it.unimib.datai.nanofaas.modules.forecastingwasm;

import it.unimib.datai.nanofaas.forecastingapi.*;
import it.unimib.datai.nanofaas.modules.forecasting.ForecastingConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import static org.assertj.core.api.Assertions.*;

class ForecastingWasmIntegrationTest {
    final ApplicationContextRunner runner = new ApplicationContextRunner().withConfiguration(
            AutoConfigurations.of(ForecastingConfiguration.class, ForecastingWasmConfiguration.class));
    ApplicationContextRunner enabled() { return runner.withPropertyValues("nanofaas.forecasting.enabled=true",
            "nanofaas.forecasting.node-id=node", "nanofaas.forecasting.window=1s", "nanofaas.forecasting.max-age=1m"); }
    @Test void disabledModuleDoesNotStartGuest() {
        runner.run(context -> { assertThat(context).hasNotFailed(); assertThat(context).doesNotHaveBean(HoltForecastAlgorithm.class); });
    }
}
