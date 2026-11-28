package com.teambrain.platform.internal;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Unit test of the error handler against a controller that always fails. */
class ApiExceptionHandlerTests {

    private static final String SENSITIVE_MESSAGE = "connection to db failed, password=hunter2";

    private final MockMvcTester mvc = MockMvcTester.create(
            MockMvcBuilders.standaloneSetup(new FailingController())
                    .setControllerAdvice(new ApiExceptionHandler())
                    .build());

    @Test
    void unexpectedExceptionBecomesGeneric500ProblemDetail() {
        assertThat(mvc.get().uri("/test/fail"))
                .hasStatus(HttpStatus.INTERNAL_SERVER_ERROR)
                .hasContentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON)
                .bodyJson()
                .isLenientlyEqualTo("""
                        {
                          "status": 500,
                          "title": "Internal Server Error",
                          "detail": "An unexpected error occurred.",
                          "instance": "/test/fail"
                        }
                        """);
    }

    @Test
    void responseIncludesErrorIdForLogCorrelation() {
        assertThat(mvc.get().uri("/test/fail"))
                .bodyJson()
                .extractingPath("$.errorId")
                .asString()
                .matches("[0-9a-f-]{36}");
    }

    @Test
    void responseNeverLeaksExceptionDetails() {
        MvcTestResult result = mvc.get().uri("/test/fail").exchange();

        assertThat(result).body().asString()
                .doesNotContain("hunter2")
                .doesNotContain(SENSITIVE_MESSAGE)
                .doesNotContain("IllegalStateException")
                .doesNotContain("FailingController")
                .doesNotContain("at com.");
    }

    @RestController
    static class FailingController {

        @GetMapping("/test/fail")
        String fail() {
            throw new IllegalStateException(SENSITIVE_MESSAGE);
        }
    }
}
