package com.teambrain;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.modulith.core.ApplicationModule;
import org.springframework.modulith.core.ApplicationModules;
import org.springframework.modulith.docs.Documenter;

/**
 * Verifies the application's module structure with Spring Modulith.
 *
 * <p>{@code verify()} fails the build on dependency cycles between modules,
 * on access to another module's internal packages, and on dependencies not
 * listed in a module's {@code allowedDependencies}.
 */
class ModularityTests {

    private static final ApplicationModules MODULES = ApplicationModules.of(TeamBrainApplication.class);

    @Test
    void moduleBoundariesAreRespected() {
        MODULES.verify();
    }

    @Test
    void allPlannedModulesAreDetected() {
        assertThat(MODULES.stream().map(ApplicationModule::getIdentifier).map(Object::toString))
                .containsExactlyInAnyOrder(
                        "admin", "agents", "answers", "audit", "connectors", "documents", "identity",
                        "indexing", "people", "permissions", "platform", "search", "shared");
    }

    /** Writes PlantUML diagrams and module canvases to build/spring-modulith-docs. */
    @Test
    void writeModuleDocumentation() {
        new Documenter(MODULES).writeDocumentation();
    }
}
