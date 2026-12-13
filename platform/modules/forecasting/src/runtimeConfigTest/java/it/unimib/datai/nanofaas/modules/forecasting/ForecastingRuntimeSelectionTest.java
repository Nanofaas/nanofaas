package it.unimib.datai.nanofaas.modules.forecasting;
import it.unimib.datai.nanofaas.forecastingapi.*;
import it.unimib.datai.nanofaas.runtimeconfigapi.RuntimeConfigExtension;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.Map;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import static org.assertj.core.api.Assertions.*;
class ForecastingRuntimeSelectionTest {
    final ApplicationContextRunner runner = new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(ForecastingConfiguration.class, ForecastingRuntimeConfiguration.class));
    @Test void runtimeConfigNamespaceSwitchesTheProviderOfTheNextQuery() {
        runner.withPropertyValues("nanofaas.forecasting.enabled=true", "nanofaas.forecasting.node-id=edge",
                "nanofaas.forecasting.window=10s", "nanofaas.forecasting.max-age=1m", "nanofaas.forecasting.provider=holt",
                "nanofaas.forecasting.holt.trend=0.2", "nanofaas.forecasting.ari.order=3")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    var namespace = context.getBean(RuntimeConfigExtension.class);
                    assertThat(namespace.snapshot()).containsEntry("provider", "holt").containsEntry("holtTrend", 0.2)
                            .containsEntry("ariOrder", 3);
                    var source = context.getBean(ForecastSource.class);
                    var now = Instant.now();
                    var query = new ForecastQuery("edge", "f", 1, now, now.plusSeconds(60));
                    assertThat(source.forecast(query).provider()).isEqualTo("holt");
                    namespace.apply(Map.of("provider", "ari"));
                    assertThat(source.forecast(query).provider()).isEqualTo("ari");
                    namespace.apply(Map.of("provider", "ewma"));
                    assertThat(source.forecast(query).provider()).isEqualTo("ewma");
                });
    }
    @Test void missingWasmProviderIsNotAdvertisedAndCannotBeSelected() {
        var enabled=runner.withPropertyValues("nanofaas.forecasting.enabled=true", "nanofaas.forecasting.node-id=edge",
                "nanofaas.forecasting.window=10s", "nanofaas.forecasting.max-age=1m");
        enabled.run(context -> {
            var namespace=context.getBean(RuntimeConfigExtension.class);
            var before=namespace.snapshot();
            assertThat(before.get("available").toString()).doesNotContain("holt_wasm");
            assertThat(namespace.validate(Map.of("provider","holt_wasm"))).isNotEmpty();
            assertThatThrownBy(()->namespace.apply(Map.of("provider","holt_wasm"))).isInstanceOf(IllegalArgumentException.class);
            assertThat(namespace.snapshot()).isEqualTo(before);
        });
        enabled.withPropertyValues("nanofaas.forecasting.provider=holt_wasm").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining("forecasting-wasm module");
        });
    }
}
