package com.teambrain.graph;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;

class StrengthTests {

    static final GraphProperties PROPS = new GraphProperties(50, 5, Duration.ofSeconds(30), Duration.ofMinutes(10), 10, 200,
            120, Map.of(), 6.0, Duration.ofDays(365), 0.5, 2.0, 0.3, 8.0, 3.5);

    @Test
    void strongNeedsDirectEvidenceInTwoSeparateDocuments() {
        // lots of points, but direct evidence in only one document (e.g. owning one design that uses Kafka)
        assertThat(Strength.of(12, 1, PROPS)).isEqualTo(Strength.GOOD);
        assertThat(Strength.of(12, 2, PROPS)).isEqualTo(Strength.STRONG);
        assertThat(Strength.of(7.9, 3, PROPS)).isEqualTo(Strength.GOOD);
        assertThat(Strength.of(3.4, 0, PROPS)).isEqualTo(Strength.LIMITED);
    }
}
