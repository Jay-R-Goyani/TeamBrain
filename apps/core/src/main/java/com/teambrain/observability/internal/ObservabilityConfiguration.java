package com.teambrain.observability.internal;

import com.teambrain.observability.TraceProperties;
import com.teambrain.shared.Traces;
import io.micrometer.core.instrument.MeterRegistry;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(TraceProperties.class)
class ObservabilityConfiguration {

    // the tracing SDK batches every SpanExporter bean: this one next to OTLP, when that is configured
    @Bean
    @ConditionalOnProperty(name = "teambrain.traces.store", havingValue = "true", matchIfMissing = true)
    SpanExporter requestTraceStore(JdbcTemplate jdbc, ObjectProvider<Traces> traces, JsonMapper json, MeterRegistry meters,
            TraceProperties props) {
        return new TraceStore(jdbc, traces, json, meters, props);
    }
}
