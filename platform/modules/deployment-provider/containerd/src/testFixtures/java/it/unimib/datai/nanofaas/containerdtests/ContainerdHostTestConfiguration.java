package it.unimib.datai.nanofaas.containerdtests;

import io.nanofaas.containerd.spi.ContainerdClient;
import it.unimib.datai.nanofaas.modules.containerddeploymentprovider.ContainerdDeploymentProviderConfiguration;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.Bean;

import static org.mockito.Mockito.mock;

/** Provide the Linux-only transport boundary for host integration tests on other platforms. */
@AutoConfiguration(before = ContainerdDeploymentProviderConfiguration.class)
public class ContainerdHostTestConfiguration {
    @Bean
    ContainerdClient testContainerdClient() {
        return mock(ContainerdClient.class);
    }
}
