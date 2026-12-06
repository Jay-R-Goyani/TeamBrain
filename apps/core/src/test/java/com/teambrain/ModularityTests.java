package com.teambrain;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.modulith.core.ApplicationModules;
import org.springframework.modulith.docs.Documenter;

class ModularityTests {

    static final ApplicationModules modules = ApplicationModules.of(TeamBrainApplication.class);

    @Test
    void verifyModuleBoundaries() {
        modules.verify();
    }

    @Test
    void allModulesAreDetected() {
        assertThat(modules.stream().map(m -> m.getIdentifier().toString()))
                .containsExactlyInAnyOrder("admin", "agents", "answers", "audit", "connectors", "documents", "graph",
                        "identity", "indexing", "observability", "people", "permissions", "platform", "search", "sensitive", "shared");
    }

    // writes diagrams to build/spring-modulith-docs
    @Test
    void writeDocs() {
        new Documenter(modules).writeDocumentation();
    }
}
