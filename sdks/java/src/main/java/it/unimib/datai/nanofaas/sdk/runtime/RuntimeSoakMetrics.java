package it.unimib.datai.nanofaas.sdk.runtime;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "nanofaas.metrics.profile", havingValue = "soak")
final class RuntimeSoakMetrics {
    RuntimeSoakMetrics(MeterRegistry registry, HandlerExecutor handlers) {
        Gauge.builder("runtime_active_handlers", handlers, HandlerExecutor::activeHandlerCount)
                .register(registry);
    }
}
