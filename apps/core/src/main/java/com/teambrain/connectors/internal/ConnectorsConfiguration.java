package com.teambrain.connectors.internal;

import com.teambrain.connectors.http.ConnectorEndpoints;
import com.teambrain.connectors.http.SourceHttp;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({ConnectorsProperties.class, SecretsProperties.class, ConnectorEndpoints.class})
class ConnectorsConfiguration {

    // one virtual thread per running sync; shutdownNow interrupts them on stop and the engine
    // records the run as failed with the cursor at the last finished page
    @Bean(destroyMethod = "shutdownNow")
    ExecutorService connectorSyncExecutor() {
        return Executors.newVirtualThreadPerTaskExecutor();
    }

    @Bean
    SourceHttp sourceHttp(JsonMapper json) {
        return new SourceHttp(json);
    }
}
