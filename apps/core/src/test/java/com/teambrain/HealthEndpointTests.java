package com.teambrain;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

@IntegrationTest
@AutoConfigureMockMvc
class HealthEndpointTests {

    @Autowired
    MockMvcTester mvc;

    @Test
    void healthShowsStatusOnly() {
        assertThat(mvc.get().uri("/actuator/health"))
                .hasStatusOk()
                .bodyJson()
                .isStrictlyEqualTo("""
                        {"status": "UP", "groups": ["liveness", "readiness"]}
                        """);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/actuator/health/liveness", "/actuator/health/readiness"})
    void probesAreUp(String path) {
        assertThat(mvc.get().uri(path))
                .hasStatusOk()
                .bodyJson()
                .isStrictlyEqualTo("""
                        {"status": "UP"}
                        """);
    }

    @ParameterizedTest
    @ValueSource(strings = {"env", "configprops", "beans", "heapdump", "threaddump",
            "loggers", "mappings", "info", "metrics", "shutdown"})
    void otherActuatorEndpointsAreHidden(String endpoint) {
        // even an authenticated admin gets 404: they're not exposed at all
        assertThat(mvc.get().uri("/actuator/" + endpoint).with(AdminTokens.admin())).hasStatus(HttpStatus.NOT_FOUND);
        assertThat(mvc.get().uri("/actuator/" + endpoint)).hasStatus(HttpStatus.UNAUTHORIZED);
    }
}
