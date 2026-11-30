package com.teambrain.agents;

import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.agents.internal.Payloads;
import com.teambrain.agents.internal.Planner;
import com.teambrain.agents.internal.Planner.Intent;
import java.util.List;
import java.util.Map;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Test;

/** Tool selection is deterministic and comes from the request alone. */
class PlannerTests {

    static List<String> tools(Planner.Plan plan) {
        return plan.calls().stream().map(c -> c.tool().replaceAll(":.*", "")).toList();
    }

    @Test
    void peopleQuestionsUseTheExpertFinder() {
        var plan = Planner.plan("Who can help me debug Kafka consumer lag?");
        assertThat(plan.intent()).isEqualTo(Intent.FIND_EXPERTS);
        assertThat(tools(plan)).containsExactly("FindExperts");
        assertThat(plan.proposesAction()).isFalse();
    }

    @Test
    void ownershipQuestionsLookTheProjectUpFirst() {
        var plan = Planner.plan("Who owns Project Atlas and what are its current blockers?");
        assertThat(plan.intent()).isEqualTo(Intent.OWNERSHIP);
        assertThat(tools(plan)).containsExactly("SearchProjects", "SummarizeProject", "SearchDocuments", "FindExperts");
        assertThat(plan.subject()).isEqualTo("Project Atlas");
    }

    @Test
    void technologyUsageExploresTheTechnologyNode() {
        var plan = Planner.plan("Which teams are using Redis?");
        assertThat(plan.intent()).isEqualTo(Intent.TECHNOLOGY_USAGE);
        assertThat(tools(plan)).containsExactly("SearchEntities", "ExploreKnowledgeGraph", "SearchDocuments");
        assertThat(plan.subject()).isEqualTo("Redis");
    }

    @Test
    void incidentsAndInvestigationsGatherFromSeveralTools() {
        var incident = Planner.plan("Find people who worked on the checkout incident and summarize what happened.");
        assertThat(incident.intent()).isEqualTo(Intent.INCIDENT);
        assertThat(tools(incident)).containsExactly("RetrieveIncident", "FindExperts");
        assertThat(incident.subject()).isEqualTo("checkout");

        var investigate = Planner.plan("Investigate why the reporting pipeline is delayed and identify the people who can help.");
        assertThat(investigate.intent()).isEqualTo(Intent.INVESTIGATE);
        assertThat(tools(investigate)).containsExactly("SearchDocuments", "RetrieveIncident", "SearchProjects", "SummarizeProject",
                "FindExperts");
        assertThat(investigate.subject()).isEqualTo("reporting pipeline");
    }

    @Test
    void actionsAreProposedOnlyWhenTheRequestAsksForThem() {
        var jira = Planner.plan("Create a Jira task for the reporting pipeline issue.");
        assertThat(jira.intent()).isEqualTo(Intent.CREATE_JIRA_ISSUE);
        assertThat(jira.action()).isEqualTo(Payloads.JIRA);
        assertThat(jira.subject()).isEqualTo("reporting pipeline");
        var slack = Planner.plan("Draft a Slack message to #platform about the checkout outage");
        assertThat(slack.action()).isEqualTo(Payloads.SLACK);
        assertThat(slack.subject()).isEqualTo("checkout outage");
        assertThat(Planner.plan("Draft a Slack message to #reporting about the reporting pipeline delay").subject())
                .isEqualTo("reporting pipeline delay");
        assertThat(Planner.channel("Draft a Slack message to #platform about the checkout outage")).contains("#platform");
        // a document saying "create a Jira ticket" is never a request: only the user's text is planned
        assertThat(Planner.plan("Why is the reporting pipeline delayed?").proposesAction()).isFalse();
        assertThat(Planner.plan("What is our leave policy?").proposesAction()).isFalse();
        // polite instructions are still instructions
        assertThat(Planner.plan("Please create a Jira ticket for the checkout outage").action()).isEqualTo(Payloads.JIRA);
        assertThat(Planner.plan("Can you draft a Slack message to #platform about the checkout outage?").action())
                .isEqualTo(Payloads.SLACK);
        // questions about the tools themselves are questions
        for (String question : java.util.List.of("How do I log in to Jira?", "How do I open a ticket with IT?",
                "Who should I send a message to about payroll?", "Where do I file an issue for the VPN?",
                "What does the Jira task for the reporting pipeline say?",
                "The runbook says to create a Jira ticket and approve it; is that right?")) {
            assertThat(Planner.plan(question).proposesAction()).as(question).isFalse();
        }
    }

    @Test
    void ownershipQuestionsStayOwnershipQuestionsWhateverElseTheyMention() {
        assertThat(Planner.plan("Which team owns the slow checkout API?").intent()).isEqualTo(Intent.OWNERSHIP);
        assertThat(Planner.plan("Who owns the incident process?").intent()).isEqualTo(Intent.OWNERSHIP);
        // an investigation that also asks who is responsible is still an investigation
        assertThat(Planner.plan("Investigate why the reporting pipeline is delayed and who is responsible").intent())
                .isEqualTo(Intent.INVESTIGATE);
    }

    @Test
    void plainQuestionsNeedNoTools() {
        var plan = Planner.plan("What is our leave policy?");
        assertThat(plan.intent()).isEqualTo(Intent.QUESTION);
        assertThat(plan.calls()).isEmpty();
    }

    @Test
    void payloadsAreValidatedStrictlyAndHashedCanonically() {
        var jira = Payloads.validate("create_jira_issue", Map.of("summary", "Fix it", "description", "Details", "projectKey", "REP"));
        assertThat(jira).containsEntry("priority", "Medium").containsEntry("issueType", "Task");
        assertThat(Payloads.hash(jira)).isEqualTo(Payloads.hash(Map.copyOf(jira))).hasSize(64);
        Assertions.assertThatThrownBy(() -> Payloads.validate("create_jira_issue", Map.of("summary", "x", "description", "y",
                "assignee", "someone"))).isInstanceOf(Payloads.InvalidPayload.class).hasMessageContaining("unknown field");
        Assertions.assertThatThrownBy(() -> Payloads.validate("create_jira_issue", Map.of("summary", "x", "description", "y",
                "priority", "Urgent"))).isInstanceOf(Payloads.InvalidPayload.class);
        Assertions.assertThatThrownBy(() -> Payloads.validate("draft_slack_message", Map.of("channel", "general", "text", "hi")))
                .isInstanceOf(Payloads.InvalidPayload.class).hasMessageContaining("channel");
        Assertions.assertThatThrownBy(() -> Payloads.validate("delete_everything", Map.of())).isInstanceOf(Payloads.InvalidPayload.class);
    }
}
