package com.teambrain.connectors.internal;

import com.teambrain.connectors.http.ConnectorEndpoints;
import com.teambrain.connectors.http.SourceHttp;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({ConnectorsProperties.class, SecretsProperties.class, ConnectorEndpoints.class})
class ConnectorsConfiguration {

    private static final Logger log = LoggerFactory.getLogger(ConnectorsConfiguration.class);

    // one virtual thread per running sync; stopped by connectorSyncShutdown below
    @Bean(destroyMethod = "")
    ExecutorService connectorSyncExecutor() {
        return Executors.newVirtualThreadPerTaskExecutor();
    }

    /*
     * On stop, running syncs are interrupted and given a few seconds to record their run as failed
     * (with the cursor at the last finished page). Depends on the DataSource so it runs before the
     * pool closes. A sync that doesn't finish in time is cleaned up by the next start
     * (SyncHousekeeping).
     */
    @Bean
    DisposableBean connectorSyncShutdown(@Qualifier("connectorSyncExecutor") ExecutorService executor,
            DataSource dataSource) {
        return () -> {
            executor.shutdownNow();
            try {
                if (!executor.awaitTermination(10, TimeUnit.SECONDS)) {
                    log.warn("Some connector syncs didn't stop within 10 s; they'll be marked interrupted on the "
                            + "next start");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
    }

    @Bean
    SourceHttp sourceHttp(JsonMapper json, ConnectorsProperties props) {
        return new SourceHttp(json, props.maxResponseBytes());
    }
}
