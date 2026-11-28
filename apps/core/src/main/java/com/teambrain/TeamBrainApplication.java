package com.teambrain;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Entry point of the TeamBrain core application.
 *
 * <p>Every direct sub-package of {@code com.teambrain} is a Spring Modulith
 * application module. Boundaries are declared in each module's
 * {@code package-info.java} and verified by {@code ModularityTests}.
 */
@SpringBootApplication
public class TeamBrainApplication {

    public static void main(String[] args) {
        SpringApplication.run(TeamBrainApplication.class, args);
    }
}
