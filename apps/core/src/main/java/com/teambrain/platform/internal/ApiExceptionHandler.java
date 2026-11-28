package com.teambrain.platform.internal;

import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * Consistent error responses for all controllers, as RFC 9457 problem details
 * ({@code application/problem+json}).
 *
 * <ul>
 *   <li>Standard Spring MVC errors (404 unknown path, 405 wrong method, 400
 *       unreadable body, ...) are handled by {@link ResponseEntityExceptionHandler}
 *       with their correct status codes.</li>
 *   <li>Any other exception becomes a generic 500. The exception message and
 *       stack trace are never sent to the caller; they are logged together with
 *       an {@code errorId} that is also returned, so the two can be correlated.</li>
 * </ul>
 */
@RestControllerAdvice
class ApiExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(Exception.class)
    ProblemDetail handleUnexpected(Exception exception) {
        String errorId = UUID.randomUUID().toString();
        log.error("Unhandled exception [errorId={}]", errorId, exception);

        ProblemDetail problem = ProblemDetail.forStatusAndDetail(
                HttpStatus.INTERNAL_SERVER_ERROR, "An unexpected error occurred.");
        problem.setProperty("errorId", errorId);
        return problem;
    }
}
