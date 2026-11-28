package com.teambrain;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

@SpringBootTest
@AutoConfigureMockMvc
class HealthEndpointTests {

    @Autowired
    private MockMvcTester mvc;

    @Test
    void healthReportsStatusWithoutComponentsOrDetails() {
        // Only "status" and the probe group names ("liveness", "readiness") are returned.
        assertThat(mvc.get().uri("/actuator/health"))
                .hasStatusOk()
                .bodyJson()
                .isStrictlyEqualTo("""
                        {"status": "UP", "groups": ["liveness", "readiness"]}
                        """);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/actuator/health/liveness", "/actuator/health/readiness"})
    void probesReportUp(String path) {
        assertThat(mvc.get().uri(path))
                .hasStatusOk()
                .bodyJson()
                .isStrictlyEqualTo("""
                        {"status": "UP"}
                        """);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/actuator/env", "/actuator/configprops", "/actuator/beans", "/actuator/heapdump",
            "/actuator/threaddump", "/actuator/loggers", "/actuator/mappings", "/actuator/info",
            "/actuator/metrics", "/actuator/shutdown"})
    void sensitiveEndpointsAreNotExposed(String path) {
        assertThat(mvc.get().uri(path)).hasStatus(HttpStatus.NOT_FOUND);
    }
}
