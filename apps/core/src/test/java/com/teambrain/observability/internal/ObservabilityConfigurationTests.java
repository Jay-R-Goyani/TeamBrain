package com.teambrain.observability.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.shared.Traces;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import tools.jackson.databind.json.JsonMapper;

/** TEAMBRAIN_TRACES_STORE switches the requests page's store on (default) and off. */
class ObservabilityConfigurationTests {

    final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(ObservabilityConfiguration.class)
            .withBean(JdbcTemplate.class, () -> new JdbcTemplate(new SimpleDriverDataSource()))
            .withBean(JsonMapper.class, () -> JsonMapper.builder().build())
            .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
            .withBean(Traces.class, () -> Traces.NOOP);

    @Test
    void theStoreIsOnUnlessTurnedOff() {
        runner.run(ctx -> assertThat(ctx).hasSingleBean(SpanExporter.class));
        runner.withPropertyValues("teambrain.traces.store=true").run(ctx -> assertThat(ctx).hasSingleBean(SpanExporter.class));
        runner.withPropertyValues("teambrain.traces.store=false").run(ctx -> assertThat(ctx).doesNotHaveBean(SpanExporter.class));
    }
}
