package it.unimib.datai.nanofaas.modules.runtimeconfig;

import it.unimib.datai.nanofaas.executionruntimeapi.SchedulerControl;
import it.unimib.datai.nanofaas.runtimeconfigapi.RuntimeConfigExtension;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.context.annotation.Bean;

// Spring checks the condition while registering this configuration, after the engine bean.
@AutoConfiguration(afterName = "it.unimib.datai.nanofaas.controlplane.service.SchedulerConfiguration")
class SchedulerRuntimeConfigConfiguration {
    @Bean
    @ConditionalOnBean(SchedulerControl.class)
    RuntimeConfigExtension schedulerRuntimeConfigExtension(SchedulerControl control) {
        return new SchedulerRuntimeConfigExtension(control);
    }
}
