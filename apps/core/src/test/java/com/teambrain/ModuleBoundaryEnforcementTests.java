package com.teambrain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.modulith.core.ApplicationModules;
import org.springframework.modulith.core.Violations;

// Makes sure the module check in ModularityTests can actually fail, using the
// small broken setups under src/test/java/archfixtures.
class ModuleBoundaryEnforcementTests {

    static ApplicationModules fixture(String name) {
        // fixtures are test classes, which Modulith skips unless told otherwise
        return ApplicationModules.of("archfixtures." + name, location -> true);
    }

    @Test
    void validSetupHasNoViolations() {
        assertThat(fixture("valid").detectViolations().hasViolations()).isFalse();
    }

    @Test
    void usingAnotherModulesInternalsFails() {
        assertThat(fixture("internalaccess").detectViolations().getMessage())
                .contains("BetaInternal", "non-exposed");
    }

    @Test
    void undeclaredDependencyFails() {
        assertThat(fixture("undeclared").detectViolations().getMessage())
                .contains("BetaApi", "Allowed targets: none");
    }

    @Test
    void cycleFails() {
        assertThat(fixture("cycle").detectViolations().getMessage()).containsIgnoringCase("cycle");
    }

    @Test
    void verifyThrows() {
        assertThatThrownBy(() -> fixture("cycle").verify()).isInstanceOf(Violations.class);
    }
}
