package com.teambrain.agents.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;

class CountParserTests {

    static final ZonedDateTime NOW = ZonedDateTime.of(2026, 12, 5, 12, 0, 0, 0, ZoneOffset.UTC);

    @Test
    void recognisesCountQuestionsAboutDocumentsOnly() {
        assertThat(CountParser.asksForCount("How many open tickets do we have?")).isTrue();
        assertThat(CountParser.asksForCount("Give me a breakdown of tickets by priority")).isTrue();
        assertThat(CountParser.asksForCount("number of policies updated this year")).isTrue();
        assertThat(CountParser.asksForCount("How many people know Kafka?")).isFalse();
        assertThat(CountParser.asksForCount("What is the hotel limit?")).isFalse();
        assertThat(CountParser.asksForCount("How many days of parental leave do we get?")).isFalse();
    }

    @Test
    void filtersGroupingAndDescription() {
        var r = CountParser.parse("How many open high-priority tickets did the support team get last month, by assignee?", NOW);
        assertThat(r.docTypes()).containsExactly("ticket", "issue");
        assertThat(r.where().get("status")).contains("open", "to do");
        assertThat(r.where().get("priority")).contains("high", "highest");
        assertThat(r.where().get("team")).contains("support");
        assertThat(r.createdAfter()).isEqualTo(Instant.parse("2026-11-01T00:00:00Z"));
        assertThat(r.createdBefore()).isEqualTo(Instant.parse("2026-12-01T00:00:00Z"));
        assertThat(r.groupBy()).isEqualTo("assignee");
        assertThat(r.description()).isEqualTo("open, high-priority tickets of the support team created last month");
    }

    @Test
    void topicsAndRelativeDates() {
        var r = CountParser.parse("How many tickets about checkout were resolved in the last 30 days?", NOW);
        assertThat(r.text()).isEqualTo("checkout");
        assertThat(r.where().get("status")).contains("resolved", "done");
        assertThat(r.createdAfter()).isEqualTo(Instant.parse("2026-11-05T00:00:00Z"));

        var byStatus = CountParser.parse("Breakdown of tickets per status in 2025", NOW);
        assertThat(byStatus.groupBy()).isEqualTo("status");
        assertThat(byStatus.where()).isEmpty();
        assertThat(byStatus.createdBefore()).isEqualTo(Instant.parse("2026-01-01T00:00:00Z"));

        var types = CountParser.parse("How many tickets by type?", NOW);
        assertThat(types.groupBy()).isEqualTo("issueType");
        // "by team" isn't a team called "by"
        assertThat(CountParser.parse("Count tickets by team", NOW).where()).doesNotContainKey("team");
    }

    @Test
    void thePlannerRoutesCountsToTheCountTool() {
        var plan = Planner.plan("How many critical bugs are still open?");
        assertThat(plan.intent()).isEqualTo(Planner.Intent.COUNT);
        assertThat(plan.calls()).extracting(Planner.Call::tool).isEqualTo(List.of("CountDocuments"));
        assertThat(Planner.plan("Who owns the checkout API?").intent()).isNotEqualTo(Planner.Intent.COUNT);
    }

    @Test
    void summaryRequestsGetTheSummaryPath() {
        var plan = Planner.plan("Summarize everything about Project Atlas");
        assertThat(plan.intent()).isEqualTo(Planner.Intent.SUMMARIZE);
        assertThat(plan.subject()).isEqualTo("Project Atlas");
        assertThat(Planner.plan("Give me an overview of the checkout migration").intent())
                .isEqualTo(Planner.Intent.SUMMARIZE);
        // a people question stays one
        assertThat(Planner.plan("Summarize who knows Kafka").intent()).isNotEqualTo(Planner.Intent.SUMMARIZE);
        assertThat(Planner.plan("What is the hotel limit?").intent()).isEqualTo(Planner.Intent.QUESTION);
    }
}
