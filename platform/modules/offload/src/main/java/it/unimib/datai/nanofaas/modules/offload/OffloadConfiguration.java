package it.unimib.datai.nanofaas.modules.offload;

import it.unimib.datai.nanofaas.offloadapi.OffloadGateway;
import it.unimib.datai.nanofaas.offloadapi.OffloadMeters;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.web.reactive.function.client.WebClient;

@AutoConfiguration
@EnableConfigurationProperties(OffloadProperties.class)
@org.springframework.context.annotation.ImportRuntimeHints(it.unimib.datai.nanofaas.modules.offload.oneshot.coordination.AuctionRuntimeHints.class)
public class OffloadConfiguration {
    private static final Logger log = LoggerFactory.getLogger(OffloadConfiguration.class);

    /**
     * One-shot injects a forecast source and a peer transport. Checked on the bean definitions, before any bean
     * is created, so a build or configuration without them is rejected by name instead of by an unsatisfied
     * dependency deep in the one-shot beans. Ordinary offload needs neither.
     */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(prefix="nanofaas.offload.one-shot",name="enabled",havingValue="true")
    static org.springframework.beans.factory.config.BeanFactoryPostProcessor oneShotRequirements() {
        return beans -> {
            if (beans.getBeanNamesForType(it.unimib.datai.nanofaas.forecastingapi.ForecastSource.class, true, false).length == 0) {
                throw new IllegalStateException("nanofaas.offload.one-shot.enabled=true needs a forecast source: "
                        + "build with the forecasting module and set nanofaas.forecasting.enabled=true");
            }
            if (beans.getBeanNamesForType(it.unimib.datai.nanofaas.p2papi.PeerTransport.class, true, false).length == 0) {
                throw new IllegalStateException("nanofaas.offload.one-shot.enabled=true needs a peer transport: "
                        + "build with the p2p-discovery module");
            }
        };
    }

    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(prefix="nanofaas.offload.one-shot",name="enabled",havingValue="true")
    it.unimib.datai.nanofaas.modules.offload.oneshot.coordination.ClockHealth oneShotClockHealth(
        @org.springframework.beans.factory.annotation.Value("${nanofaas.offload.one-shot.clock-threshold}") java.time.Duration threshold,
        @org.springframework.beans.factory.annotation.Value("${nanofaas.offload.one-shot.clock-max-age}") java.time.Duration maxAge) {
        return new it.unimib.datai.nanofaas.modules.offload.oneshot.coordination.ClockHealth(threshold,maxAge,java.time.Instant::now);
    }
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(prefix="nanofaas.offload.one-shot",name="enabled",havingValue="true")
    it.unimib.datai.nanofaas.modules.offload.oneshot.coordination.EpochSettings oneShotEpochSettings(
        @org.springframework.beans.factory.annotation.Value("${nanofaas.offload.one-shot.auction-budget}") java.time.Duration budget,
        @org.springframework.beans.factory.annotation.Value("${nanofaas.offload.one-shot.peer-timeout}") java.time.Duration peerTimeout,
        @org.springframework.beans.factory.annotation.Value("${nanofaas.offload.one-shot.solver-budget}") java.time.Duration solverBudget,
        @org.springframework.beans.factory.annotation.Value("${nanofaas.offload.one-shot.max-rounds:100}") int rounds,
        @org.springframework.beans.factory.annotation.Value("${nanofaas.offload.one-shot.parallelism:4}") int parallelism,
        @org.springframework.beans.factory.annotation.Value("${nanofaas.offload.one-shot.queue-capacity:64}") int queue,
        @org.springframework.beans.factory.annotation.Value("${nanofaas.offload.one-shot.max-peers:16}") int peers,
        @org.springframework.beans.factory.annotation.Value("${nanofaas.offload.one-shot.max-auction-fraction:0.1}") double fraction) {
        return new it.unimib.datai.nanofaas.modules.offload.oneshot.coordination.EpochSettings(budget,peerTimeout,solverBudget,rounds,parallelism,queue,peers,fraction);
    }
    @Bean(destroyMethod="close")
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(prefix="nanofaas.offload.one-shot",name="enabled",havingValue="true")
    it.unimib.datai.nanofaas.modules.offload.oneshot.coordination.EpochCoordinator oneShotEpochCoordinator(
        it.unimib.datai.nanofaas.p2papi.PeerTransport peers,
        it.unimib.datai.nanofaas.forecastingapi.ForecastSource forecasts,
        ObjectProvider<it.unimib.datai.nanofaas.modules.offload.oneshot.coordination.EpochInput.Factory> inputs,
        it.unimib.datai.nanofaas.modules.offload.oneshot.coordination.EpochSettings settings,
        it.unimib.datai.nanofaas.modules.offload.oneshot.coordination.ClockHealth health,
        @org.springframework.beans.factory.annotation.Value("${nanofaas.offload.one-shot.enabled:false}") boolean enabled) {
        return new it.unimib.datai.nanofaas.modules.offload.oneshot.coordination.EpochCoordinator(peers,(epoch,from,until)->inputs.getObject().freeze(epoch,from,until),settings,health,enabled);
    }

    @org.springframework.context.annotation.Configuration(proxyBeanMethods=false)
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(prefix="nanofaas.offload.one-shot",name="enabled",havingValue="true")
    static class OneShotAdministration {
        @Bean it.unimib.datai.nanofaas.modules.offload.oneshot.api.OneShotConfigurationStore oneShotConfigs() {
            return new it.unimib.datai.nanofaas.modules.offload.oneshot.api.OneShotConfigurationStore();
        }
        @Bean it.unimib.datai.nanofaas.modules.offload.oneshot.api.ServiceProfileStore oneShotProfiles() { return new it.unimib.datai.nanofaas.modules.offload.oneshot.api.ServiceProfileStore(); }
        @Bean it.unimib.datai.nanofaas.modules.offload.oneshot.api.EpochEventStore oneShotEvents() { return new it.unimib.datai.nanofaas.modules.offload.oneshot.api.EpochEventStore(10000); }
        @Bean it.unimib.datai.nanofaas.modules.offload.oneshot.api.ProfileEpochInputFactory oneShotInputs(
            it.unimib.datai.nanofaas.modules.offload.oneshot.api.OneShotConfigurationStore configs,it.unimib.datai.nanofaas.modules.offload.oneshot.api.ServiceProfileStore profiles,
            it.unimib.datai.nanofaas.controlplaneapi.registry.FunctionCatalogView catalog,it.unimib.datai.nanofaas.controlplaneapi.registry.ManagedReplicaControl control,
            it.unimib.datai.nanofaas.p2papi.PeerTransport peers,it.unimib.datai.nanofaas.forecastingapi.ForecastSource forecasts) {
            return new it.unimib.datai.nanofaas.modules.offload.oneshot.api.ProfileEpochInputFactory(configs,profiles,catalog,control,peers,forecasts);
        }
        @Bean(destroyMethod="close") it.unimib.datai.nanofaas.modules.offload.oneshot.actuation.ReplicaPlanActuator oneShotActuator(
            it.unimib.datai.nanofaas.controlplaneapi.registry.ManagedReplicaControl control,it.unimib.datai.nanofaas.controlplaneapi.registry.FunctionCatalogView catalog,
            it.unimib.datai.nanofaas.p2papi.PeerTransport peers,it.unimib.datai.nanofaas.modules.offload.oneshot.coordination.ClockHealth health,
            @org.springframework.beans.factory.annotation.Value("${nanofaas.offload.one-shot.preparation-budget}") java.time.Duration budget,
            @org.springframework.beans.factory.annotation.Value("${nanofaas.offload.one-shot.drain-grace:30s}") java.time.Duration grace,
            @org.springframework.beans.factory.annotation.Value("${nanofaas.offload.one-shot.enabled:false}") boolean enabled) {
            return new it.unimib.datai.nanofaas.modules.offload.oneshot.actuation.ReplicaPlanActuator(control,catalog,peers,java.time.Instant::now,health::healthy,budget,grace,enabled);
        }
        @Bean(destroyMethod="close") it.unimib.datai.nanofaas.modules.offload.oneshot.api.OneShotOperations oneShotOperations(
            it.unimib.datai.nanofaas.modules.offload.oneshot.api.OneShotConfigurationStore configs,it.unimib.datai.nanofaas.modules.offload.oneshot.api.ServiceProfileStore profiles,
            it.unimib.datai.nanofaas.modules.offload.oneshot.api.ProfileEpochInputFactory inputs,it.unimib.datai.nanofaas.modules.offload.oneshot.coordination.EpochCoordinator coordinator,
            it.unimib.datai.nanofaas.modules.offload.oneshot.actuation.ReplicaPlanActuator actuator,it.unimib.datai.nanofaas.modules.offload.oneshot.api.EpochEventStore events,
            it.unimib.datai.nanofaas.p2papi.PeerTransport peers,io.micrometer.core.instrument.MeterRegistry meters,
            @org.springframework.beans.factory.annotation.Value("${nanofaas.offload.one-shot.enabled:false}") boolean enabled) {
            return new it.unimib.datai.nanofaas.modules.offload.oneshot.api.OneShotOperations(configs,profiles,inputs,coordinator,actuator,events,peers,meters,enabled);
        }
        @Bean it.unimib.datai.nanofaas.modules.offload.oneshot.routing.PlanRouter oneShotRouter(
            it.unimib.datai.nanofaas.modules.offload.oneshot.actuation.ReplicaPlanActuator actuator,it.unimib.datai.nanofaas.modules.offload.oneshot.api.OneShotConfigurationStore configs,
            it.unimib.datai.nanofaas.modules.offload.oneshot.api.OneShotOperations operations,it.unimib.datai.nanofaas.p2papi.PeerTransport peers) {
            return new it.unimib.datai.nanofaas.modules.offload.oneshot.routing.PlanRouter(actuator::activePlan,()->configs.snapshot().map(it.unimib.datai.nanofaas.modules.offload.oneshot.api.OneShotConfigurationStore.Snapshot::settings),operations::settingsFor,peers,()->java.util.concurrent.ThreadLocalRandom.current().nextDouble(),actuator::transitionQueueNode);
        }
        @Bean it.unimib.datai.nanofaas.modules.offload.oneshot.api.OneShotController oneShotController(
            it.unimib.datai.nanofaas.modules.offload.oneshot.api.OneShotOperations operations,it.unimib.datai.nanofaas.modules.offload.oneshot.api.ServiceProfileStore profiles,
            it.unimib.datai.nanofaas.modules.offload.oneshot.api.EpochEventStore events,it.unimib.datai.nanofaas.modules.offload.oneshot.coordination.ClockHealth health,
            @org.springframework.beans.factory.annotation.Value("${nanofaas.offload.one-shot.enabled:false}") boolean enabled) {
            return new it.unimib.datai.nanofaas.modules.offload.oneshot.api.OneShotController(operations,profiles,events,health,enabled);
        }
    }

    @Bean
    OffloadGateway moduleOffloadGateway(OffloadProperties properties,
                                        ObjectProvider<WebClient> webClient,
                                        ObjectProvider<OffloadMeters> metrics,
                                        ObjectProvider<it.unimib.datai.nanofaas.modules.offload.oneshot.routing.PlanRouter> planned,
                                        @org.springframework.beans.factory.annotation.Value("${nanofaas.offload.one-shot.enabled:false}") boolean oneShotEnabled) {
        if (Boolean.TRUE.equals(properties.enabled()) && !properties.hasTarget()) {
            log.warn("Offload module loaded without nanofaas.offload.target-url; "
                    + "only functions declaring their own offload.targetUrl can offload");
        }
        var gateway=new DefaultOffloadGateway(properties,webClient::getObject,metrics.getObject());
        gateway.plannedRouting(oneShotEnabled?planned.getIfAvailable():null);return gateway;
    }
}
