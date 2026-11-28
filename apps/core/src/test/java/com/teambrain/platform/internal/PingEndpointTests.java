package com.teambrain.platform.internal;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

@SpringBootTest
@AutoConfigureMockMvc
class PingEndpointTests {

    @Autowired
    private MockMvcTester mvc;

    @Test
    void pingReturnsOkWithApplicationName() {
        assertThat(mvc.get().uri("/api/v1/ping"))
                .hasStatusOk()
                .hasContentTypeCompatibleWith(MediaType.APPLICATION_JSON)
                .bodyJson()
                .isLenientlyEqualTo("""
                        {"status": "ok", "application": "teambrain-core"}
                        """);
    }

    @Test
    void wrongMethodReturns405ProblemDetail() {
        assertThat(mvc.post().uri("/api/v1/ping"))
                .hasStatus(HttpStatus.METHOD_NOT_ALLOWED)
                .hasHeader("Allow", "GET")
                .hasContentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON)
                .bodyJson()
                .isLenientlyEqualTo("""
                        {"status": 405, "title": "Method Not Allowed", "instance": "/api/v1/ping"}
                        """);
    }

    @Test
    void unknownApiPathReturns404ProblemDetail() {
        assertThat(mvc.get().uri("/api/v1/does-not-exist"))
                .hasStatus(HttpStatus.NOT_FOUND)
                .hasContentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON)
                .bodyJson()
                .isLenientlyEqualTo("""
                        {"status": 404, "title": "Not Found", "instance": "/api/v1/does-not-exist"}
                        """);
        assertThat(mvc.get().uri("/api/v1/does-not-exist"))
                .bodyJson().extractingPath("$.detail").asString().doesNotContainIgnoringCase("static");
    }
}
