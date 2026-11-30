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
 * Returns RFC 9457 problem details for every error. The base class already
 * covers the standard MVC errors (404, 405, 400...); this adds a catch-all 500
 * that hides the exception from the caller and logs it with an id they can
 * quote back to us.
 */
@RestControllerAdvice
class ApiExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(Exception.class)
    ProblemDetail handleUnexpected(Exception ex) {
        // the request id when there is one, so the caller's quote finds every log line of the request
        String requestId = RequestIdFilter.current();
        String errorId = requestId != null ? requestId : UUID.randomUUID().toString();
        log.error("Unhandled exception, errorId={}", errorId, ex);

        ProblemDetail problem = ProblemDetail.forStatusAndDetail(
                HttpStatus.INTERNAL_SERVER_ERROR, "An unexpected error occurred.");
        problem.setProperty("errorId", errorId);
        return problem;
    }
}
