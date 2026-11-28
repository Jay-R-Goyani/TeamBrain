package com.teambrain.platform.internal;

import com.teambrain.platform.ApiPaths;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Foundation/verification endpoint: confirms the API layer is up and routing
 * requests. Not a business API, and not a health check (use
 * {@code /actuator/health} for that). It returns no data that needs authorization.
 */
@RestController
class PingController {

    private final String applicationName;

    PingController(@Value("${spring.application.name}") String applicationName) {
        this.applicationName = applicationName;
    }

    @GetMapping(ApiPaths.V1 + "/ping")
    PingResponse ping() {
        return new PingResponse("ok", applicationName);
    }

    record PingResponse(String status, String application) {
    }
}
