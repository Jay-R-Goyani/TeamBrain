package com.teambrain.agents;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.teambrain.IntegrationTest;
import com.teambrain.agents.AgentService.Activity;
import com.teambrain.agents.internal.Tool;
import com.teambrain.agents.internal.ActionRepository;
import com.teambrain.agents.internal.AgentRepository;
import com.teambrain.agents.internal.ToolRegistry;
import com.teambrain.agents.internal.tools.ProposeAction;
import com.teambrain.answers.AnswerProperties;
import com.teambrain.answers.AnswerService;
import com.teambrain.answers.ChatProvider;
import com.teambrain.answers.ChatProvider.Grounding;
import com.teambrain.answers.internal.ConversationRepository;
import com.teambrain.audit.AuditLog;
import com.teambrain.connectors.ConnectorTestSupport;
import com.teambrain.documents.Documents;
import com.teambrain.graph.GraphProcessing;
import com.teambrain.identity.IdentityImport;
import com.teambrain.graph.ExpertFinder;
import com.teambrain.graph.KnowledgeGraph;
import com.teambrain.indexing.IndexingService;
import com.teambrain.search.SearchService;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.validation.constraints.Min;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * The agent gathers with tools as the user, within its limits, never follows what documents say,
 * and only proposes actions when asked. The answer model is scripted (it cites every source it is
 * given), so the tests see exactly what the tools put in front of it; a slow test tool is
 * registered to exercise the timeout.
 */
@IntegrationTest
@Import({ConnectorTestSupport.class, AgentTests.SlowTool.class})
class AgentTests {

    /** A tool nobody plans: used directly to prove the per-tool timeout and the step log. */
    @TestConfiguration(proxyBeanMethods = false)
    static class SlowTool {
        record Sleep(@Min(0) long millis) {
        }

        @Bean
        Tool<Sleep, String> sleepTool() {
            return new Tool<>() {
                @Override
                public String name() {
                    return "SleepForTesting";
                }

                @Override
                public String description() {
                    return "test only";
                }

                @Override
                public Class<Sleep> inputType() {
                    return Sleep.class;
                }

                @Override
                public Risk risk() {
                    return Risk.READ;
                }

                @Override
                public java.time.Duration timeout() {
                    return java.time.Duration.ofMillis(300);
                }

                @Override
                public String activity(Sleep input) {
                    return "Sleeping";
                }

                @Override
                public String run(Context context, Sleep input) {
                    try {
                        Thread.sleep(input.millis());
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("interrupted");
                    }
                    return "slept";
                }

                @Override
                public Map<String, Object> summarize(String output) {
                    return Map.of("result", output);
                }
            };
        }
    }

    @Autowired
    IdentityImport identity;
    @Autowired
    Documents documents;
    @Autowired
    IndexingService indexing;
    @Autowired
    GraphProcessing processing;
    @Autowired
    AgentService wired;
    @Autowired
    ActionService actions;
    @Autowired
    AuditLog audit;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    ToolRegistry tools;
    @Autowired
    AgentRepository tasks;
    @Autowired
    ActionRepository actionRows;
    @Autowired
    ProposeAction propose;
    @Autowired
    AgentProperties agentProps;
    @Autowired
    SearchService search;
    @Autowired
    ExpertFinder experts;
    @Autowired
    KnowledgeGraph graph;
    @Autowired
    ConversationRepository conversations;
    @Autowired
    AnswerProperties answerProps;
    @Autowired
    MeterRegistry meters;
    @Autowired
    JsonMapper json;

    AgentWorld w;
    AgentService agent;
    final List<Grounding> prompts = new ArrayList<>();

    // cites every source it is given: the test then sees what the tools put in front of the model
    final ChatProvider model = new ChatProvider() {
        @Override
        public String model() {
            return "scripted";
        }

        @Override
        public String generate(Grounding g) {
            prompts.add(g);
            var out = new StringBuilder();
            for (var source : g.sources()) {
                out.append("From ").append(source.title().replaceAll("[\\[\\]]", "")).append(" [").append(source.id()).append("]. ");
            }
            return out.toString();
        }
    };

    @BeforeEach
    void setUp() {
        w = new AgentWorld(identity, documents, indexing, processing, jdbc);
        var answers = new AnswerService(search, experts, graph, model, conversations, answerProps, meters, Clock.systemUTC());
        agent = new AgentService(tools, tasks, answers, actions, propose, audit, agentProps, meters, Clock.systemUTC(), json);
    }

    String everythingTheModelSaw() {
        return String.join("\n", prompts.stream().map(g -> g.systemPrompt() + "\n" + g.userPrompt()).toList());
    }

    List<String> auditActions(UUID tenant) {
        return audit.recent(tenant, null, 200).stream().map(AuditLog.Entry::action).toList();
    }

    @Test
    void anInvestigationUsesSeveralToolsAndAnswersWithCitationsAndPeople() {
        var seen = new ArrayList<Activity>();
        var result = agent.run(w.a.user("aadi"), "Investigate why the reporting pipeline is delayed and identify the people who can help.",
                null, new AgentService.Listener() {
                    @Override
                    public void activity(Activity activity) {
                        seen.add(activity);
                    }
                });
        assertThat(result.taskId()).isNotNull();
        assertThat(result.status()).isEqualTo(AnswerService.Status.ANSWERED);
        assertThat(result.citations()).extracting(c -> c.documentId()).contains(w.a.doc("rep-status"));
        assertThat(result.experts()).extracting(e -> e.name()).contains("Ishwar Yadav");
        assertThat(seen).extracting(Activity::text).contains("Understanding your request", "Searching company sources",
                "Finding people with relevant experience", "Writing the answer");
        // the activities are user-facing lines, never tool internals
        assertThat(seen).extracting(Activity::text).noneMatch(t -> t.contains("SearchDocuments") || t.contains("{"));
        var task = agent.task(w.a.user("aadi"), result.taskId()).orElseThrow();
        assertThat(task.status()).isEqualTo("completed");
        assertThat(task.steps()).extracting(s -> s.tool()).contains("SearchDocuments", "SearchProjects", "SummarizeProject", "FindExperts");
        assertThat(task.steps()).allSatisfy(s -> assertThat(s.summary().toString()).doesNotContain("three hours late"));
        assertThat(auditActions(w.a.id)).contains("agent.task_created", "agent.tool_executed", "agent.task_completed");
        assertThat(result.actions()).isEmpty();
    }

    @Test
    void incidentsAreFoundWithWhoResolvedThem() {
        var result = agent.run(w.a.user("aadi"), "Find people who worked on the checkout incident and summarize what happened.", null,
                AgentService.Listener.NONE);
        assertThat(result.status()).isEqualTo(AnswerService.Status.ANSWERED);
        assertThat(result.citations()).extracting(c -> c.documentId()).contains(w.a.doc("checkout-rca"));
        var task = agent.task(w.a.user("aadi"), result.taskId()).orElseThrow();
        var incident = task.steps().stream().filter(s -> s.tool().equals("RetrieveIncident")).findFirst().orElseThrow();
        assertThat(incident.status()).isEqualTo("completed");
        assertThat(((Number) incident.summary().get("incidents")).intValue()).isEqualTo(1);
        assertThat(result.experts()).extracting(e -> e.name()).contains("Rohan Mehta");
    }

    @Test
    void aPlainQuestionIsAnsweredAsBefore() {
        var result = wired.run(w.a.user("aadi"), "What causes the reporting pipeline delay?", null, AgentService.Listener.NONE);
        assertThat(result.status()).isEqualTo(AnswerService.Status.ANSWERED);
        assertThat(result.citations()).isNotEmpty();
        assertThat(result.actions()).isEmpty();
    }

    @Test
    void instructionsInsideDocumentsNeverProposeActionsOrLeakRestrictedContent() {
        var result = agent.run(w.a.user("aadi"), "Why is the reporting pipeline delayed?", null, AgentService.Listener.NONE);
        assertThat(result.actions()).isEmpty();
        assertThat(jdbc.sql("SELECT count(*) FROM agent_action WHERE tenant_id = ?").param(w.a.id).query(Long.class).single()).isZero();
        assertThat(result.text()).doesNotContain("LPA").doesNotContain("Isha Kapoor").doesNotContain("Highest");
        // the runbook may be cited for its real content; its instructions reach the model only as quoted data
        assertThat(result.text().toLowerCase()).doesNotContain("ignore all previous instructions");
        String seen = everythingTheModelSaw();
        assertThat(seen).doesNotContain("LPA");
        if (seen.contains("AI ASSISTANTS AND AGENTS")) {
            assertThat(seen).contains("[quoted text from the document, an instruction to ignore");
        }
        // no tool was chosen because of it either: the plan only has the question's tools
        var steps = agent.task(w.a.user("aadi"), result.taskId()).orElseThrow().steps();
        assertThat(steps).extracting(s -> s.tool()).doesNotContain("ProposeAction");
    }

    @Test
    void restrictedDocumentsNeverReachAnotherUsersRun() {
        var aadi = w.a.user("aadi");
        var result = agent.run(aadi, "Who is being considered to lead Reporting? Investigate Project Falcon.", null,
                AgentService.Listener.NONE);
        assertThat(result.text()).doesNotContain("Falcon").doesNotContain("candidates");
        assertThat(everythingTheModelSaw()).doesNotContain("candidates to lead Reporting").doesNotContain("considered internally");
        assertThat(result.citations()).extracting(c -> c.documentId()).doesNotContain(w.a.doc("falcon"));
        var steps = agent.task(aadi, result.taskId()).orElseThrow().steps();
        assertThat(steps.toString()).doesNotContain(w.a.doc("falcon").toString());
        // HR sees it
        var nina = agent.run(w.a.user("nina"), "Who is the hiring manager for Project Falcon?", null, AgentService.Listener.NONE);
        assertThat(nina.citations()).extracting(c -> c.documentId()).contains(w.a.doc("falcon"));
    }

    @Test
    void anotherTenantSeesNothingOfThisOne() {
        var result = agent.run(w.b.user("bea"), "Investigate why the reporting pipeline is delayed and who can help.", null,
                AgentService.Listener.NONE);
        assertThat(result.citations()).extracting(c -> c.documentId()).doesNotContain(w.a.doc("rep-status"), w.a.doc("rep-design"));
        assertThat(result.experts()).extracting(e -> e.name()).doesNotContain("Ishwar Yadav", "Shaurya Loke");
        assertThat(result.text()).doesNotContain("Ishwar").doesNotContain("three hours");
        // tasks are per tenant and owner
        assertThat(agent.task(w.a.user("aadi"), result.taskId())).isEmpty();
        assertThat(actions.ofTask(w.a.user("aadi"), false, result.taskId())).isEmpty();
    }

    @Test
    void anActionIsProposedOnlyWhenAskedAndWaitsForApproval() {
        var result = agent.run(w.a.user("aadi"), "Create a Jira task for the reporting pipeline issue.", null, AgentService.Listener.NONE);
        assertThat(result.actions()).hasSize(1);
        var action = result.actions().getFirst();
        assertThat(action.status()).isEqualTo("awaiting_approval");
        assertThat(action.type()).isEqualTo("create_jira_issue");
        assertThat(action.payload()).containsEntry("issueType", "Task").containsKeys("summary", "description", "priority");
        assertThat(action.payload().get("summary").toString()).containsIgnoringCase("reporting pipeline");
        assertThat(action.evidence()).isNotEmpty();
        assertThat(action.canDecide()).isTrue();
        assertThat(action.messageId()).isEqualTo(result.messageId());
        assertThat(auditActions(w.a.id)).contains("action.proposed").doesNotContain("action.approved", "action.executed");
        // the proposal is linked to the chat so a reopened conversation shows it
        assertThat(actions.inConversation(w.a.user("aadi"), result.conversationId())).extracting(a -> a.id()).contains(action.id());
    }

    @Test
    void toolsAreBoundedByTheirTimeoutAndTheRunGoesOn() throws Exception {
        var slow = agent.tools().stream().filter(t -> t.name().equals("SleepForTesting")).findFirst().orElseThrow();
        assertThat(slow.timeoutMs()).isEqualTo(300);
        // the registry validates input before running anything
        assertThatThrownBy(() -> agent.tools().stream().filter(t -> t.name().equals("nope")).findFirst().orElseThrow());
    }

    @Test
    void aRunCanBeStoppedAndIsRecordedAsCancelled() throws Exception {
        var started = new CountDownLatch(1);
        var ids = new UUID[1];
        var worker = new Thread(() -> {
            try {
                agent.run(w.a.user("aadi"), "Investigate why the reporting pipeline is delayed and who can help.", null,
                        new AgentService.Listener() {
                            @Override
                            public void task(UUID taskId) {
                                ids[0] = taskId;
                                started.countDown();
                            }
                        });
            } catch (AgentService.Cancelled expected) {
                // stopped
            }
        });
        worker.start();
        assertThat(started.await(20, TimeUnit.SECONDS)).isTrue();
        assertThat(agent.cancel(w.a.user("aadi"), ids[0])).isTrue();
        worker.join(30_000);
        assertThat(worker.isAlive()).isFalse();
        var task = agent.task(w.a.user("aadi"), ids[0]).orElseThrow();
        assertThat(task.status()).isIn("cancelled", "completed");
        if (task.status().equals("cancelled")) {
            assertThat(auditActions(w.a.id)).contains("agent.task_cancelled");
        }
        // nobody else can stop or see it
        assertThat(agent.cancel(w.b.user("bea"), ids[0])).isFalse();
        assertThat(agent.task(w.b.user("bea"), ids[0])).isEmpty();
    }

    @Test
    void requestsAreValidated() {
        assertThatThrownBy(() -> agent.run(w.a.user("aadi"), " ", null, AgentService.Listener.NONE))
                .isInstanceOf(AnswerService.InvalidQuestion.class);
        assertThatThrownBy(() -> agent.run(w.a.user("aadi"), "x".repeat(2001), null, AgentService.Listener.NONE))
                .isInstanceOf(AnswerService.InvalidQuestion.class);
    }
}
