package com.teambrain.platform.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.AdminTokens;
import com.teambrain.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

@IntegrationTest
@AutoConfigureMockMvc
class PingEndpointTests {

    @Autowired
    MockMvcTester mvc;

    @Test
    void ping() {
        assertThat(mvc.get().uri("/api/v1/ping"))
                .hasStatusOk()
                .hasContentTypeCompatibleWith(MediaType.APPLICATION_JSON)
                .bodyJson()
                .isLenientlyEqualTo("""
                        {"status": "ok", "application": "teambrain-core"}
                        """);
    }

    @Test
    void postIsNotAllowed() {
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
    void anonymousRequestsToOtherPathsAreRejected() {
        assertThat(mvc.get().uri("/api/v1/does-not-exist")).hasStatus(HttpStatus.UNAUTHORIZED);
        assertThat(mvc.get().uri("/api/v1/admin/connectors?tenant=kayzen")).hasStatus(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void adminApiNeedsTheAdminRole() {
        assertThat(mvc.get().uri("/api/v1/admin/connectors?tenant=kayzen").with(AdminTokens.user()))
                .hasStatus(HttpStatus.FORBIDDEN);
    }

    @Test
    void unknownPathIs404() {
        var result = mvc.get().uri("/api/v1/does-not-exist").with(AdminTokens.user()).exchange();

        assertThat(result)
                .hasStatus(HttpStatus.NOT_FOUND)
                .hasContentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON)
                .bodyJson()
                .isLenientlyEqualTo("""
                        {"status": 404, "title": "Not Found", "instance": "/api/v1/does-not-exist"}
                        """);
        // static resource handling is off, so the message shouldn't mention it
        assertThat(result).bodyJson().extractingPath("$.detail").asString()
                .doesNotContainIgnoringCase("static");
    }
}
