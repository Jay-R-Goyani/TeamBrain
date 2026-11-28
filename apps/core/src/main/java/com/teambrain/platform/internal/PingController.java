package com.teambrain.platform.internal;

import com.teambrain.platform.ApiPaths;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

// Quick "is the API up" endpoint. For real health checks use /actuator/health.
@RestController
class PingController {

    private final String appName;

    PingController(@Value("${spring.application.name}") String appName) {
        this.appName = appName;
    }

    @GetMapping(ApiPaths.V1 + "/ping")
    Pong ping() {
        return new Pong("ok", appName);
    }

    record Pong(String status, String application) {
    }
}
