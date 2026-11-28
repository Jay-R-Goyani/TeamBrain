package com.teambrain.connectors.internal;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({ConnectorsProperties.class, SecretsProperties.class})
class ConnectorsConfiguration {

    // one virtual thread per running sync; shutdownNow interrupts them on stop, and the
    // engine records the run as failed with its cursor saved up to the last finished page
    @Bean(destroyMethod = "shutdownNow")
    ExecutorService connectorSyncExecutor() {
        return Executors.newVirtualThreadPerTaskExecutor();
    }
}
