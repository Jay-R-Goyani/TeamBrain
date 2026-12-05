package com.teambrain.observability;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * The dashboard and the alert rules take percentiles of TeamBrain's timers; a timer only has the buckets
 * for that when its histogram is switched on in the configuration, otherwise the panel stays empty and
 * the alert never fires.
 */
class DashboardMetricsTests {

    static final Path INFRA = Path.of("../../infra/observability");
    static final Pattern BUCKET = Pattern.compile("(teambrain_[a-z_]+?)_seconds_bucket");

    @Test
    void everyPercentileTheDashboardAndAlertsUseHasItsHistogram() throws IOException {
        String used = Files.readString(INFRA.resolve("grafana/dashboards/teambrain.json"))
                + Files.readString(INFRA.resolve("alerts.yml"));
        String config = Files.readString(Path.of("src/main/resources/application.yaml"));
        var timers = new TreeSet<String>();
        var m = BUCKET.matcher(used);
        while (m.find()) {
            timers.add(m.group(1).replace('_', '.'));
        }
        assertThat(timers).isNotEmpty().contains("teambrain.llm.call", "teambrain.llm.first.token");
        for (String timer : timers) {
            // Prometheus names turn every '.' into '_': accept either spelling of the last part in the config
            String underscored = timer.substring(0, timer.lastIndexOf('.')) + "_" + timer.substring(timer.lastIndexOf('.') + 1);
            assertThat(config.contains("        " + timer + ": true") || config.contains("        " + underscored + ": true"))
                    .as("percentiles-histogram for %s in application.yaml", timer).isTrue();
        }
    }
}
