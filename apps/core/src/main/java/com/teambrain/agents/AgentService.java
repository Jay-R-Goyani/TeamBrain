package com.teambrain.agents;

import com.teambrain.agents.ActionService.ActionView;
import com.teambrain.agents.internal.ActionRepository;
import com.teambrain.agents.internal.AgentRepository;
import com.teambrain.agents.internal.AgentRepository.Step;
import com.teambrain.agents.internal.Payloads;
import com.teambrain.agents.internal.Planner;
import com.teambrain.agents.internal.Planner.Call;
import com.teambrain.agents.internal.Planner.Plan;
import com.teambrain.agents.internal.Planner.Results;
import com.teambrain.agents.internal.Tool;
import com.teambrain.agents.internal.ToolRegistry;
import com.teambrain.agents.internal.ToolRegistry.ToolInputException;
import com.teambrain.agents.internal.tools.CompareDocuments.Comparison;
import com.teambrain.agents.internal.tools.ExploreKnowledgeGraph.Exploration;
import com.teambrain.agents.internal.tools.Inputs;
import com.teambrain.agents.internal.tools.ProposeAction;
import com.teambrain.agents.internal.tools.RetrieveDocument.Document;
import com.teambrain.agents.internal.tools.RetrieveIncident.Incidents;
import com.teambrain.agents.internal.tools.SearchDocuments.Hits;
import com.teambrain.agents.internal.tools.SummarizeProject.Fact;
import com.teambrain.agents.internal.tools.SummarizeProject.Summary;
import com.teambrain.answers.AnswerService;
import com.teambrain.answers.AnswerService.Answer;
import com.teambrain.agents.internal.tools.CountDocuments.Counted;
import com.teambrain.answers.AnswerService.Gathered;
import com.teambrain.answers.Citation;
import com.teambrain.audit.AuditLog;
import com.teambrain.graph.EntityType;
import com.teambrain.graph.ExpertFinder;
import com.teambrain.graph.ExpertFinder.Expert;
import com.teambrain.graph.KnowledgeGraph.EntityView;
import com.teambrain.graph.Relation;
import com.teambrain.graph.Strength;
import com.teambrain.permissions.CurrentUsers.CurrentUser;
import com.teambrain.search.SearchService.PassageAddress;
import com.teambrain.shared.Traces;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * One agent run: plan (deterministic) → tools (bounded, as the user) → answer (the normal answer
 * pipeline, with what the tools found put first) → optionally one proposal for approval. Every
 * step is logged and audited; the run can be stopped between steps and is cut off by time and
 * call limits. Tool outputs feed the answer as evidence and later tool inputs only as ids; text
 * from documents never selects a tool or triggers a proposal.
 */
@Service
public class AgentService {

    private static final Logger log = LoggerFactory.getLogger(AgentService.class);
    private static final int GATHERED_PASSAGES = 10;

    public static class Cancelled extends RuntimeException {
        Cancelled() {
            super("the run was stopped");
        }
    }

    public static class TooBusy extends RuntimeException {
        TooBusy() {
            super("you already have an agent run in progress; wait for it or stop it first");
        }
    }

    /** Streaming callbacks: the task id first, then activity lines, then the answer's own stages and text. */
    public interface Listener {
        Listener NONE = new Listener() {
        };

        default void task(UUID taskId) {
        }

        default void activity(Activity activity) {
        }

        default void stage(String stage) {
        }

        default void delta(String text) {
        }
    }

    /** A concise line about what the agent is doing; status: running, done, failed, skipped. */
    public record Activity(String text, String status) {
    }

    public record StepView(int ordinal, String tool, String activity, String status, Map<String, Object> summary,
            Integer durationMs, String error) {
    }

    public record TaskView(UUID id, String status, String intent, String request, List<Activity> activities, int toolCalls,
            UUID conversationId, UUID messageId, Instant startedAt, Instant finishedAt, String error, List<StepView> steps,
            List<ActionView> actions) {
    }

    /** The answer, as {@code POST /answers} returns it, plus the run and any proposal it made. */
    public record Result(UUID conversationId, UUID messageId, AnswerService.Status status, String text, List<Citation> citations,
            String model, long latencyMs, List<Expert> experts, UUID taskId, List<Activity> activities, List<ActionView> actions) {
    }

    public record ToolInfo(String name, String description, String risk, String input, long timeoutMs) {
    }

    private static final class Running {
        final UUID userId;
        final Thread thread;
        volatile boolean cancelled;

        Running(UUID userId, Thread thread) {
            this.userId = userId;
            this.thread = thread;
        }
    }

    private final ToolRegistry tools;
    private final AgentRepository tasks;
    private final AnswerService answers;
    private final ActionService actions;
    private final ProposeAction propose;
    private final AuditLog audit;
    private final AgentProperties props;
    private final MeterRegistry meters;
    private final Clock clock;
    private final JsonMapper json;
    private final Map<UUID, Running> running = new ConcurrentHashMap<>();
    private final ExecutorService toolRuns = Executors.newVirtualThreadPerTaskExecutor();
    private final Traces traces;

    AgentService(ToolRegistry tools, AgentRepository tasks, AnswerService answers, ActionService actions, ProposeAction propose,
            AuditLog audit, AgentProperties props, MeterRegistry meters, Clock clock, JsonMapper json) {
        this(tools, tasks, answers, actions, propose, audit, props, meters, clock, json, Traces.NOOP);
    }

    @Autowired
    AgentService(ToolRegistry tools, AgentRepository tasks, AnswerService answers, ActionService actions, ProposeAction propose,
            AuditLog audit, AgentProperties props, MeterRegistry meters, Clock clock, JsonMapper json, Traces traces) {
        this.traces = traces;
        this.tools = tools;
        this.tasks = tasks;
        this.answers = answers;
        this.actions = actions;
        this.propose = propose;
        this.audit = audit;
        this.props = props;
        this.meters = meters;
        this.clock = clock;
        this.json = json;
    }

    @PreDestroy
    void close() {
        toolRuns.shutdownNow();
    }

    // a restart leaves no run alive; rows still 'running' are from before it
    @EventListener(ApplicationReadyEvent.class)
    void failStaleTasks() {
        int n = tasks.failStale(clock.instant());
        if (n > 0) {
            log.info("Marked {} agent tasks interrupted by the restart as failed", n);
        }
    }

    public List<ToolInfo> tools() {
        return tools.all().stream().map(t -> new ToolInfo(t.name(), t.description(), t.risk().name().toLowerCase(Locale.ROOT),
                t.inputType().getSimpleName(), (t.timeout() == null ? props.toolTimeout() : t.timeout()).toMillis())).toList();
    }

    /** Runs the request to completion on the calling thread; stop it from another thread with {@link #cancel}. */
    public Result run(CurrentUser user, String request, UUID conversationId, Listener listener) {
        try (var step = traces.step("agent run")) {
            try {
                var result = run(user, request, conversationId, listener, step);
                step.tag("agent.status", result.status().name().toLowerCase(Locale.ROOT))
                        .tag("agent.proposals", result.actions().size()).tag("agent.task", result.taskId().toString());
                return result;
            } catch (RuntimeException e) {
                step.fail(e);
                throw e;
            }
        }
    }

    private Result run(CurrentUser user, String request, UUID conversationId, Listener listener, Traces.Step span) {
        String q = request == null ? "" : request.strip();
        if (q.isEmpty() || q.length() > 2000) {
            throw new AnswerService.InvalidQuestion();
        }
        UUID tenant = user.ref().tenantId();
        UUID userId = user.ref().userId();
        if (conversationId != null && !answers.owns(user, conversationId)) {
            // checked before anything is recorded against it
            throw new AnswerService.NotFound("conversation");
        }
        Plan ruled;
        Plan plan;
        try (var planning = traces.step("plan")) {
            ruled = Planner.plan(q);
            // requests the rules don't recognise: the model may choose read-only tools (it sees only the request)
            plan = ruled.intent() == Planner.Intent.QUESTION && props.modelPlanner() && answers.usesModel()
                    && q.split("\\s+").length >= MODEL_PLANNER_MIN_WORDS ? modelPlan(user, q).orElse(ruled) : ruled;
            planning.tag("agent.intent", plan.intent().name().toLowerCase(Locale.ROOT))
                    .tag("agent.planner", plan == ruled ? "rules" : "model").tag("agent.planned_calls", plan.calls().size())
                    .tag("agent.proposes_action", plan.proposesAction());
        }
        span.tag("agent.intent", plan.intent().name().toLowerCase(Locale.ROOT));
        var state = new Running(userId, Thread.currentThread());
        UUID taskId;
        // check and claim together, so parallel requests can't all pass the limit
        synchronized (running) {
            if (running.values().stream().filter(r -> r.userId.equals(userId)).count() >= props.maxConcurrentTasks()) {
                throw new TooBusy();
            }
            taskId = UUID.randomUUID();
            running.put(taskId, state);
        }
        try {
            tasks.create(tenant, taskId, userId, conversationId, q, plan.intent().name().toLowerCase(Locale.ROOT));
        } catch (RuntimeException e) {
            running.remove(taskId);
            throw e;
        }
        audit.record(tenant, actor(user), "agent.task_created", "agent_task", taskId.toString(), Map.of("intent",
                plan.intent().name().toLowerCase(Locale.ROOT), "plannedCalls", plan.calls().size(),
                "proposesAction", plan.proposesAction(), "planner", plan == ruled ? "rules" : "model"));
        listener.task(taskId);
        var activities = new ArrayList<Activity>();
        var results = new Results();
        int calls = 0;
        try {
            activity(listener, activities, new Activity("Understanding your request", "done"));
            var context = new Tool.Context(user, taskId, System.nanoTime() + props.taskTimeout().toNanos());
            int ordinal = 0;
            for (Call call : plan.calls()) {
                if (state.cancelled) {
                    throw new Cancelled();
                }
                if (calls >= props.maxToolCalls() || context.expired()) {
                    activity(listener, activities, new Activity("Stopped looking further (limit reached)", "skipped"));
                    break;
                }
                Object input = call.input().apply(results);
                if (input == null) {
                    continue;
                }
                var tool = tools.get(toolName(call.tool()));
                calls++;
                var step = execute(tool, input, context, ++ordinal, listener, activities);
                tasks.step(tenant, taskId, step.record());
                if (step.output() != null) {
                    results.put(call.tool(), step.output());
                }
            }
            if (state.cancelled) {
                throw new Cancelled();
            }
            var relay = new AnswerService.Listener() {
                @Override
                public void stage(String stage) {
                    listener.stage(stage);
                }

                @Override
                public void delta(String text) {
                    listener.delta(text);
                }
            };
            Answer answer;
            if (plan.intent() == Planner.Intent.SUMMARIZE) {
                activity(listener, activities, new Activity("Reading everything relevant and writing a summary", "running"));
                answer = answers.summarize(user, q, plan.subject(), conversationId, relay);
                done(activities, "Reading everything relevant and writing a summary");
            } else {
                activity(listener, activities, new Activity("Writing the answer", "running"));
                answer = answers.ask(user, q, conversationId, relay, gather(plan, results));
                done(activities, "Writing the answer");
            }
            var proposals = new ArrayList<ActionView>();
            if (plan.proposesAction() && !state.cancelled && answer.status() != AnswerService.Status.ERROR) {
                var input = proposal(user, plan, q, answer, results);
                var step = execute(propose, input, context, ++ordinal, listener, activities);
                tasks.step(tenant, taskId, step.record());
                if (step.output() instanceof ActionView view) {
                    proposals.add(view);
                }
                calls++;
            }
            tasks.finish(tenant, taskId, "completed", answer.conversationId(), answer.messageId(), calls, rows(activities), null);
            audit.record(tenant, actor(user), "agent.task_completed", "agent_task", taskId.toString(), Map.of("toolCalls", calls,
                    "status", answer.status().name().toLowerCase(Locale.ROOT), "actions", proposals.size(), "message",
                    answer.messageId().toString()));
            meters.counter("teambrain.agents.tasks", "outcome", "completed").increment();
            return new Result(answer.conversationId(), answer.messageId(), answer.status(), answer.text(), answer.citations(),
                    answer.model(), answer.latencyMs(), answer.experts(), taskId, List.copyOf(activities), proposals);
        } catch (Cancelled e) {
            tasks.finish(tenant, taskId, "cancelled", null, null, calls, rows(activities), null);
            audit.record(tenant, actor(user), "agent.task_cancelled", "agent_task", taskId.toString(), Map.of("toolCalls", calls));
            meters.counter("teambrain.agents.tasks", "outcome", "cancelled").increment();
            throw e;
        } catch (RuntimeException e) {
            if (state.cancelled) {
                tasks.finish(tenant, taskId, "cancelled", null, null, calls, rows(activities), null);
                audit.record(tenant, actor(user), "agent.task_cancelled", "agent_task", taskId.toString(), Map.of("toolCalls", calls));
                throw new Cancelled();
            }
            log.warn("Agent task {} failed: {}", taskId, e.getClass().getSimpleName());
            tasks.finish(tenant, taskId, "failed", null, null, calls, rows(activities), e.getClass().getSimpleName());
            audit.record(tenant, actor(user), "agent.task_failed", "agent_task", taskId.toString(), Map.of("toolCalls", calls,
                    "error", e.getClass().getSimpleName()));
            meters.counter("teambrain.agents.tasks", "outcome", "failed").increment();
            throw e;
        } finally {
            running.remove(taskId);
        }
    }

    static final int MODEL_PLANNER_MIN_WORDS = 6;

    private Optional<Plan> modelPlan(CurrentUser user, String request) {
        try {
            var plan = Planner.fromModel(answers.instruct(user, Planner.modelPlannerSystem(),
                    Planner.modelPlannerPrompt(request)), request, json);
            meters.counter("teambrain.agents.model_plans", "outcome", plan.isPresent() ? "planned" : "none").increment();
            return plan;
        } catch (RuntimeException e) {
            // no plan is the safe default: the request is answered as a plain question
            log.warn("Model planner failed: {}", e.getClass().getSimpleName());
            meters.counter("teambrain.agents.model_plans", "outcome", "failed").increment();
            return Optional.empty();
        }
    }

    /** Stops a running task of this user between steps (and interrupts the step in flight). */
    public boolean cancel(CurrentUser user, UUID taskId) {
        var state = running.get(taskId);
        boolean mine = state != null && state.userId.equals(user.ref().userId());
        if (mine) {
            state.cancelled = true;
            state.thread.interrupt();
        }
        // whichever instance runs it, the row records the decision
        boolean updated = tasks.cancel(user.ref().tenantId(), user.ref().userId(), taskId);
        return mine || updated;
    }

    public Optional<TaskView> task(CurrentUser user, UUID taskId) {
        return tasks.find(user.ref().tenantId(), user.ref().userId(), taskId).map(t -> new TaskView(t.id(), t.status(), t.intent(),
                t.request(), t.activities().stream().map(a -> new Activity(a.text(), a.status())).toList(), t.toolCalls(),
                t.conversationId(), t.messageId(), t.startedAt(), t.finishedAt(), t.error(),
                tasks.steps(t.tenantId(), t.id()).stream().map(s -> new StepView(s.ordinal(), s.tool(), s.activity(), s.status(),
                        s.summary(), s.durationMs(), s.error())).toList(),
                actions.ofTask(user, false, t.id())));
    }

    /** For the workspace admin: runs in the last day by outcome, runs in flight, actions by status. */
    public Map<String, Object> status(UUID tenantId) {
        var out = new LinkedHashMap<String, Object>();
        out.put("tasksLast24h", tasks.countByStatus(tenantId, clock.instant().minusSeconds(86_400)));
        out.put("running", running.size());
        out.put("actions", actions.countByStatus(tenantId));
        out.put("limits", Map.of("maxToolCalls", props.maxToolCalls(), "toolTimeoutMs", props.toolTimeout().toMillis(),
                "taskTimeoutMs", props.taskTimeout().toMillis(), "actionMode", props.actionMode()));
        return out;
    }

    // ---- tool execution ----------------------------------------------------------------------

    private record Outcome(Step record, Object output) {
    }

    /** Validates, runs with a timeout, retries a read once on an unexpected failure; never throws. */
    private <I, O> Outcome execute(Tool<I, O> tool, Object rawInput, Tool.Context context, int ordinal, Listener listener,
            List<Activity> activities) {
        try (var step = traces.step("tool " + tool.name()).tag("tool.name", tool.name())
                .tag("tool.risk", tool.risk().name().toLowerCase(Locale.ROOT))) {
            var outcome = execute(tool, rawInput, context, ordinal, listener, activities, step);
            step.tag("tool.status", outcome.record().status());
            if (!"completed".equals(outcome.record().status())) {
                step.fail(outcome.record().status());
            }
            return outcome;
        }
    }

    private <I, O> Outcome execute(Tool<I, O> tool, Object rawInput, Tool.Context context, int ordinal, Listener listener,
            List<Activity> activities, Traces.Step step) {
        long started = System.nanoTime();
        String activity;
        I input;
        try {
            input = tools.validate(tool, rawInput);
            activity = tool.activity(input);
        } catch (ToolInputException e) {
            activity(listener, activities, new Activity("Skipped a step with invalid input", "failed"));
            audit.record(context.user().ref().tenantId(), actor(context.user()), "agent.tool_failed", "agent_task",
                    context.taskId().toString(), Map.of("tool", tool.name(), "error", "invalid input"));
            return new Outcome(new Step(ordinal, tool.name(), "invalid input", "failed", Map.of(), Map.of(), 0, e.getMessage()), null);
        }
        activity(listener, activities, new Activity(activity, "running"));
        var timeout = tool.timeout() == null ? props.toolTimeout() : tool.timeout();
        if (tool.risk() == Tool.Risk.READ) {
            // reads share the run's budget: a tool can't take longer than what's left of it
            long left = Math.max(1, (context.deadlineNanos() - System.nanoTime()) / 1_000_000);
            timeout = java.time.Duration.ofMillis(Math.min(timeout.toMillis(), left));
        }
        int attempts = tool.risk() == Tool.Risk.READ ? 2 : 1;
        String error = null;
        for (int attempt = 1; attempt <= attempts; attempt++) {
            step.tag("tool.attempts", attempt);
            Future<O> work = toolRuns.submit(traces.wrap(() -> tool.run(context, input)));
            try {
                O output = work.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
                int ms = (int) ((System.nanoTime() - started) / 1_000_000);
                var summary = tool.summarize(output);
                done(activities, activity);
                audit.record(context.user().ref().tenantId(), actor(context.user()), "agent.tool_executed", "agent_task",
                        context.taskId().toString(), Map.of("tool", tool.name(), "durationMs", ms, "attempt", attempt));
                meters.counter("teambrain.agents.tools", "tool", tool.name(), "outcome", "ok").increment();
                return new Outcome(new Step(ordinal, tool.name(), activity, "completed", describe(tool, input), summary, ms, null),
                        output);
            } catch (TimeoutException e) {
                work.cancel(true);
                error = "timed out after " + timeout.toMillis() + " ms";
                break;  // a timeout isn't retried: the budget is shared by the whole run
            } catch (InterruptedException e) {
                work.cancel(true);
                Thread.currentThread().interrupt();
                error = "stopped";
                break;
            } catch (ExecutionException e) {
                Throwable cause = e.getCause() == null ? e : e.getCause();
                // the class only: provider and database messages can carry internal details
                error = cause.getClass().getSimpleName();
                if (cause instanceof IllegalArgumentException || Thread.currentThread().isInterrupted()) {
                    break;
                }
            }
        }
        int ms = (int) ((System.nanoTime() - started) / 1_000_000);
        fail(activities, activity);
        log.warn("Agent tool {} failed: {}", tool.name(), error);
        audit.record(context.user().ref().tenantId(), actor(context.user()), "agent.tool_failed", "agent_task",
                context.taskId().toString(), Map.of("tool", tool.name(), "error", error, "durationMs", ms));
        meters.counter("teambrain.agents.tools", "tool", tool.name(), "outcome", "failed").increment();
        return new Outcome(new Step(ordinal, tool.name(), activity, Thread.currentThread().isInterrupted() ? "cancelled" : "failed",
                describe(tool, input), Map.of(), ms, error), null);
    }

    // the step log keeps ids and query words, never a proposal's text
    private <I> Map<String, Object> describe(Tool<I, ?> tool, I input) {
        if (input instanceof Inputs.Proposal p) {
            return Map.of("type", p.type(), "evidence", p.evidence().size());
        }
        return json.convertValue(input, new TypeReference<Map<String, Object>>() { });
    }

    private static String toolName(String call) {
        int at = call.indexOf(':');
        return at < 0 ? call : call.substring(0, at);
    }

    // ---- what the tools found, for the answer --------------------------------------------------

    private Gathered gather(Plan plan, Results results) {
        var passages = new LinkedHashSet<PassageAddress>();
        var notes = new ArrayList<String>();
        results.get("RetrieveIncident", Incidents.class).ifPresent(inc -> {
            for (var incident : inc.incidents()) {
                notes.add(describe(incident));
                evidenceOf(incident, passages, 4);
            }
            inc.documents().stream().limit(3).forEach(h -> passages.add(new PassageAddress(h.documentId(), h.passage())));
            if (inc.incidents().isEmpty() && inc.documents().isEmpty()) {
                notes.add("No incident about this was found in the sources the user can read.");
            }
        });
        results.get("SummarizeProject", Summary.class).filter(Summary::found).ifPresent(s -> {
            notes.add(describe(s));
            s.evidence().stream().limit(4).forEach(passages::add);
        });
        results.get("ExploreKnowledgeGraph", Exploration.class).filter(Exploration::found).ifPresent(x -> {
            notes.add(describe(x.entity()));
            evidenceOf(x.entity(), passages, 5);
        });
        results.get("CompareDocuments", Comparison.class).ifPresent(c -> {
            for (Document d : List.of(c.first(), c.second())) {
                if (d.found()) {
                    d.passages().stream().limit(3).forEach(p -> passages.add(new PassageAddress(d.documentId(), p.passage())));
                }
            }
        });
        for (String tool : List.of("SearchDocuments", "SearchDocuments:first", "SearchDocuments:second")) {
            results.get(tool, Hits.class).ifPresent(h -> h.hits().stream().limit(4)
                    .forEach(x -> passages.add(new PassageAddress(x.documentId(), x.passage()))));
        }
        var counted = results.get("CountDocuments", Counted.class);
        if (counted.isPresent()) {
            return new Gathered(List.of(), null, null, null, new AnswerService.Computed(describe(counted.get()),
                    counted.get().tally().examples().stream().map(id -> new PassageAddress(id, 0)).toList()));
        }
        var people = results.get("FindExperts", ExpertFinder.Result.class).orElse(null);
        String text = notes.isEmpty() ? null : "What TeamBrain's knowledge graph found (context only; cite the sources above, "
                + "which are the documents named here, never this list):\n- " + String.join("\n- ", notes);
        return new Gathered(passages.stream().limit(GATHERED_PASSAGES).toList(), text, people, focus(plan));
    }

    static final int MAX_COUNT_ROWS = 15;

    // a count written by TeamBrain, not a model: the number(s), what was counted, and how sure it is
    static String describe(Counted c) {
        var t = c.tally();
        String what = c.request().description();
        if (t.total() == 0) {
            return "I couldn't find any " + what + " in the sources you can read." + (t.partial()
                    ? " Some items are still having their permissions confirmed with their source, so try again shortly."
                    : "");
        }
        var out = new StringBuilder("**").append(t.total()).append("** ").append(what)
                .append(" (counting only what you can read).");
        if (t.groupBy() != null && !t.groups().isEmpty()) {
            String heading = switch (t.groupBy()) {
                case "issueType" -> "Type";
                case "docType" -> "Kind";
                default -> Character.toUpperCase(t.groupBy().charAt(0)) + t.groupBy().substring(1);
            };
            out.append("\n\n| ").append(heading).append(" | Count |\n|---|---:|\n");
            long other = 0;
            int rows = 0;
            for (var e : t.groups().entrySet()) {
                if (rows++ < MAX_COUNT_ROWS) {
                    String key = e.getKey() == null || e.getKey().isBlank() ? "(not set)"
                            : e.getKey().replace("|", "/").replace("_", " ");
                    out.append("| ").append(key).append(" | ").append(e.getValue()).append(" |\n");
                } else {
                    other += e.getValue();
                }
            }
            if (other > 0) {
                out.append("| (other) | ").append(other).append(" |\n");
            }
        }
        if (t.partial()) {
            out.append("\n\nSome matching items are still having their permissions confirmed with their source, so the real "
                    + "number may be a little higher.");
        }
        return out.toString().strip();
    }

    // a task ("create a ticket for X") is answered as the question behind it; the request itself is stored as asked
    private static String focus(Plan plan) {
        return switch (plan.intent()) {
            case CREATE_JIRA_ISSUE, DRAFT_SLACK_MESSAGE -> "Summarize what is known about " + plan.subject()
                    + ": what the problem is, its impact, and what is blocked or planned.";
            default -> null;
        };
    }

    private static void evidenceOf(EntityView view, LinkedHashSet<PassageAddress> out, int max) {
        int n = 0;
        for (var r : view.relationships()) {
            if (r.type() == Relation.MENTIONED) {
                continue;
            }
            for (var v : r.evidence()) {
                if (v.documentId() != null && v.passage() != null && n < max) {
                    out.add(new PassageAddress(v.documentId(), v.passage()));
                    n++;
                }
            }
        }
    }

    private static String describe(EntityView e) {
        var parts = new ArrayList<String>();
        for (var r : e.relationships()) {
            if (r.type() == Relation.MENTIONED) {
                continue;
            }
            String label = switch (r.type()) {
                case OWNS -> "in".equals(r.direction()) ? "owned by" : "owns";
                case OWNED_BY -> "in".equals(r.direction()) ? "owns" : "owned by team";
                case RESOLVED -> "in".equals(r.direction()) ? "resolved by" : "resolved";
                case WORKED_ON -> "in".equals(r.direction()) ? "worked on by" : "worked on";
                case AFFECTS -> "in".equals(r.direction()) ? "affected by" : "affects";
                case USES -> "in".equals(r.direction()) ? "used by" : "uses";
                case INVOLVES -> "in".equals(r.direction()) ? "involved in" : "involves";
                default -> r.type().name().toLowerCase(Locale.ROOT).replace('_', ' ');
            };
            String hedge = r.strength() == Strength.LIMITED ? " (limited evidence)" : "";
            parts.add(label + " " + r.other().name() + hedge + sources(r.evidence()));
            if (parts.size() >= 8) {
                break;
            }
        }
        return e.type().name().charAt(0) + e.type().name().substring(1).toLowerCase(Locale.ROOT) + " '" + e.name() + "': "
                + (parts.isEmpty() ? "no relationships visible to you" : String.join("; ", parts));
    }

    private static String describe(Summary s) {
        var parts = new ArrayList<String>();
        if (!s.owners().isEmpty()) {
            parts.add("owners: " + names(s.owners()));
        }
        if (!s.teams().isEmpty()) {
            parts.add("owning team: " + names(s.teams()));
        }
        if (!s.technologies().isEmpty()) {
            parts.add("uses: " + technologies(s.technologies()));
        }
        if (!s.people().isEmpty()) {
            parts.add("people who worked on it: " + names(s.people()));
        }
        if (!s.incidents().isEmpty()) {
            parts.add("incidents: " + names(s.incidents()));
        }
        if (!s.decisions().isEmpty()) {
            parts.add("decisions: " + names(s.decisions()));
        }
        String kind = s.project().type() == EntityType.SERVICE ? "Service" : "Project";
        return kind + " '" + s.project().name() + "': " + (parts.isEmpty() ? "nothing visible to you" : String.join("; ", parts));
    }

    // a technology only older sources mention, next to newer ones, may have been replaced: say so with
    // its date, and leave the judgement to the sources (the prompt prefers the most recent)
    private static String technologies(List<Fact> facts) {
        var newest = facts.stream().map(Fact::latest).filter(java.util.Objects::nonNull).max(java.util.Comparator.naturalOrder())
                .orElse(null);
        return String.join(", ", facts.stream().limit(8).map(f -> {
            String label = f.entity().name() + (f.strength() == Strength.LIMITED ? " (limited evidence)" : "");
            if (newest != null && f.latest() != null && f.latest().isBefore(newest.minus(java.time.Duration.ofDays(180)))) {
                label += " (only in sources up to " + java.time.format.DateTimeFormatter.ISO_LOCAL_DATE
                        .withZone(java.time.ZoneOffset.UTC).format(f.latest()) + ", older than the rest; check whether it was replaced)";
            }
            return label;
        }).toList());
    }

    private static String names(List<Fact> facts) {
        return String.join(", ", facts.stream().limit(6)
                .map(f -> f.entity().name() + (f.strength() == Strength.LIMITED ? " (limited evidence)" : "")).toList());
    }

    private static String sources(List<com.teambrain.graph.KnowledgeGraph.EvidenceView> evidence) {
        var titles = new LinkedHashSet<String>();
        evidence.stream().map(v -> v.title()).filter(t -> t != null).limit(2).forEach(t -> titles.add("'" + t + "'"));
        return titles.isEmpty() ? "" : " [see " + String.join(", ", titles) + "]";
    }

    // ---- proposals -------------------------------------------------------------------------------

    private Inputs.Proposal proposal(CurrentUser user, Plan plan, String request, Answer answer, Results results) {
        boolean grounded = answer.status() == AnswerService.Status.ANSWERED;
        String body = grounded ? answer.text().replaceAll("\\s*\\[\\d{1,2}]", "") : "Requested in TeamBrain by " + user.displayName()
                + ": \"" + request + "\"\n\nTeamBrain found no supporting documents the requester can read; please add details.";
        var evidence = new ArrayList<Inputs.Evidence>();
        var seen = new LinkedHashSet<UUID>();
        var sources = new ArrayList<String>();
        for (var c : answer.citations()) {
            if (seen.add(c.documentId())) {
                evidence.add(new Inputs.Evidence(c.documentId(), c.title()));
                sources.add("- " + (c.title() == null ? "Untitled" : c.title()) + (c.url() == null ? "" : " (" + c.url() + ")"));
            }
        }
        if (!sources.isEmpty()) {
            body += "\n\nSources (from TeamBrain):\n" + String.join("\n", sources);
        }
        String subject = capitalize(plan.subject());
        String reason = "You asked: \"" + request + "\". TeamBrain gathered " + evidence.size() + " source"
                + (evidence.size() == 1 ? "" : "s") + " about " + plan.subject() + " and drafted this from them"
                + (grounded ? "." : "; it found no supporting documents, so the draft only restates your request.");
        var payload = new LinkedHashMap<String, Object>();
        if (plan.action() == Payloads.JIRA) {
            String lower = request.toLowerCase(Locale.ROOT);
            payload.put("projectKey", projectKey(results));
            payload.put("issueType", lower.contains("bug") ? "Bug" : "Task");
            payload.put("summary", subject.length() > 255 ? subject.substring(0, 252) + "..." : subject);
            payload.put("description", body.length() > 8000 ? body.substring(0, 7997) + "..." : body);
            payload.put("priority", lower.matches(".*\\b(urgent|critical|outage|sev ?1|p1)\\b.*") ? "High" : "Medium");
            return new Inputs.Proposal(Payloads.JIRA.type(), "Create Jira issue: " + subject, reason,
                    "Creates one issue in Jira" + (payload.get("projectKey") == null ? " (choose the project key before approving)" : "")
                            + ("live".equals(props.actionMode())
                                    ? ". Approving creates it in Jira, as the workspace's Jira connection."
                                    : ". In this environment execution is simulated: nothing is sent to Jira."), payload, evidence,
                    answer.conversationId(), answer.messageId());
        }
        payload.put("channel", Planner.channel(request).orElse("#general"));
        payload.put("text", body.length() > 4000 ? body.substring(0, 3997) + "..." : body);
        return new Inputs.Proposal(Payloads.SLACK.type(), "Draft Slack message about " + subject, reason,
                "Saves a draft for " + payload.get("channel") + ". In this environment nothing is posted to Slack.", payload, evidence,
                answer.conversationId(), answer.messageId());
    }

    // a ticket key prefix the graph learned for the project ("ATLAS" from ATLAS-12), if any
    private static String projectKey(Results results) {
        return results.get("SummarizeProject", Summary.class).filter(Summary::found)
                .map(s -> s.project().detail()).filter(d -> d != null && d.matches("[A-Z][A-Z0-9]{1,9}")).orElse(null);
    }

    private static String capitalize(String s) {
        return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    // ---- activities --------------------------------------------------------------------------------

    private static void activity(Listener listener, List<Activity> activities, Activity a) {
        activities.add(a);
        listener.activity(a);
    }

    private static void done(List<Activity> activities, String text) {
        replace(activities, text, "done");
    }

    private static void fail(List<Activity> activities, String text) {
        replace(activities, text, "failed");
    }

    private static void replace(List<Activity> activities, String text, String status) {
        for (int i = activities.size() - 1; i >= 0; i--) {
            if (activities.get(i).text().equals(text) && activities.get(i).status().equals("running")) {
                activities.set(i, new Activity(text, status));
                return;
            }
        }
    }

    private static List<AgentRepository.Activity> rows(List<Activity> activities) {
        return activities.stream().map(a -> new AgentRepository.Activity(a.text(), "running".equals(a.status()) ? "failed" : a.status()))
                .toList();
    }

    static String actor(CurrentUser user) {
        return "user:" + user.ref().userId();
    }

    static List<ActionRepository.EvidenceRef> refs(List<Inputs.Evidence> evidence) {
        return evidence.stream().map(e -> new ActionRepository.EvidenceRef(e.documentId(), e.title())).toList();
    }
}
