package com.teambrain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;
import org.springframework.modulith.core.ApplicationModules;
import org.springframework.modulith.core.Violations;

/**
 * Proves that the verification in {@link ModularityTests} actually rejects
 * violations, using small fixture structures in the {@code archfixtures}
 * test package. Without these tests, a misconfigured verification that never
 * fails would look exactly like a clean architecture.
 */
class ModuleBoundaryEnforcementTests {

    // Fixtures live in test sources, which Spring Modulith ignores by default.
    private static final ImportOption INCLUDE_TEST_CLASSES = location -> true;

    private static Violations violationsIn(String fixture) {
        return ApplicationModules.of("archfixtures." + fixture, INCLUDE_TEST_CLASSES).detectViolations();
    }

    @Test
    void validStructurePasses() {
        assertThat(violationsIn("valid").hasViolations()).isFalse();
    }

    @Test
    void accessToAnotherModulesInternalPackageIsRejected() {
        Violations violations = violationsIn("internalaccess");

        assertThat(violations.hasViolations()).isTrue();
        assertThat(violations.getMessage()).contains("BetaInternal").contains("non-exposed");
    }

    @Test
    void dependencyNotListedInAllowedDependenciesIsRejected() {
        Violations violations = violationsIn("undeclared");

        assertThat(violations.hasViolations()).isTrue();
        assertThat(violations.getMessage()).contains("BetaApi").contains("Allowed targets: none");
    }

    @Test
    void cycleBetweenModulesIsRejected() {
        Violations violations = violationsIn("cycle");

        assertThat(violations.hasViolations()).isTrue();
        assertThat(violations.getMessage()).containsIgnoringCase("cycle");
    }

    @Test
    void verifyThrowsOnViolations() {
        assertThatThrownBy(() -> ApplicationModules.of("archfixtures.cycle", INCLUDE_TEST_CLASSES).verify())
                .isInstanceOf(Violations.class);
    }
}
