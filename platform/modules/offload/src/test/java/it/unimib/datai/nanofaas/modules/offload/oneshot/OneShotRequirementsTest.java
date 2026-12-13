package it.unimib.datai.nanofaas.modules.offload.oneshot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import it.unimib.datai.nanofaas.controlplaneapi.registry.FunctionCatalogView;
import it.unimib.datai.nanofaas.controlplaneapi.registry.ManagedReplicaControl;
import it.unimib.datai.nanofaas.forecastingapi.ForecastSource;
import it.unimib.datai.nanofaas.modules.offload.OffloadConfiguration;
import it.unimib.datai.nanofaas.modules.offload.oneshot.api.OneShotOperations;
import it.unimib.datai.nanofaas.controlplaneapi.routing.OffloadMeters;
import it.unimib.datai.nanofaas.p2papi.PeerTransport;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** One-shot needs a forecast source and a peer transport; without one, startup names the missing module (#369). */
class OneShotRequirementsTest {

    private final ApplicationContextRunner offload = new ApplicationContextRunner()
            // As in the application: @Value durations such as 5s need Boot's conversion service.
            .withInitializer(context -> context.getBeanFactory().setConversionService(
                    org.springframework.boot.convert.ApplicationConversionService.getSharedInstance()))
            .withConfiguration(AutoConfigurations.of(OffloadConfiguration.class,
                    it.unimib.datai.nanofaas.modules.offload.OneShotConfiguration.class))
            .withBean(FunctionCatalogView.class, () -> mock(FunctionCatalogView.class))
            .withBean(ManagedReplicaControl.class, () -> mock(ManagedReplicaControl.class))
            .withBean(OffloadMeters.class, () -> mock(OffloadMeters.class))
            .withBean(MeterRegistry.class, SimpleMeterRegistry::new);

    private final ApplicationContextRunner oneShot = offload.withPropertyValues(
            "nanofaas.offload.one-shot.enabled=true",
            "nanofaas.offload.one-shot.auction-budget=5s", "nanofaas.offload.one-shot.peer-timeout=500ms",
            "nanofaas.offload.one-shot.solver-budget=1s", "nanofaas.offload.one-shot.preparation-budget=5s",
            "nanofaas.offload.one-shot.clock-threshold=100ms", "nanofaas.offload.one-shot.clock-max-age=5m");

    @Test
    void withoutAForecastSourceStartupNamesForecasting() {
        oneShot.withBean(PeerTransport.class, () -> mock(PeerTransport.class)).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("forecasting").hasMessageContaining("nanofaas.forecasting.enabled=true");
        });
    }

    @Test
    void withoutAPeerTransportStartupNamesP2pDiscovery() {
        oneShot.withBean(ForecastSource.class, () -> mock(ForecastSource.class)).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("p2p-discovery");
        });
    }

    @Test
    void withForecastingAndP2pOneShotStarts() {
        oneShot.withBean(PeerTransport.class, () -> mock(PeerTransport.class))
                .withBean(ForecastSource.class, () -> mock(ForecastSource.class))
                .run(context -> assertThat(context).hasNotFailed().hasSingleBean(OneShotOperations.class));
    }

    @Test
    void ordinaryOffloadNeedsNeither() {
        offload.run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(OneShotOperations.class));
    }
}
