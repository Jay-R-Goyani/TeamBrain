package com.teambrain.platform.internal;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

class ApiExceptionHandlerTests {

    MockMvcTester mvc = MockMvcTester.create(MockMvcBuilders.standaloneSetup(new BrokenController())
            .setControllerAdvice(new ApiExceptionHandler())
            .build());

    @Test
    void unexpectedErrorBecomesGeneric500() {
        assertThat(mvc.get().uri("/boom"))
                .hasStatus(HttpStatus.INTERNAL_SERVER_ERROR)
                .hasContentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON)
                .bodyJson()
                .isLenientlyEqualTo("""
                        {
                          "status": 500,
                          "title": "Internal Server Error",
                          "detail": "An unexpected error occurred.",
                          "instance": "/boom"
                        }
                        """);
    }

    @Test
    void includesErrorId() {
        assertThat(mvc.get().uri("/boom"))
                .bodyJson()
                .extractingPath("$.errorId").asString()
                .matches("[0-9a-f-]{36}");
    }

    @Test
    void doesNotLeakTheException() {
        assertThat(mvc.get().uri("/boom"))
                .body().asString()
                .doesNotContain("hunter2", "IllegalStateException", "BrokenController", "at com.");
    }

    @RestController
    static class BrokenController {

        @GetMapping("/boom")
        String boom() {
            throw new IllegalStateException("db login failed, password=hunter2");
        }
    }
}
