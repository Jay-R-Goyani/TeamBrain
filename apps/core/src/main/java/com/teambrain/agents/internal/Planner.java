package com.teambrain.agents.internal;

import com.teambrain.agents.internal.tools.ExploreKnowledgeGraph.Exploration;
import com.teambrain.agents.internal.tools.Inputs.DocumentId;
import com.teambrain.agents.internal.tools.Inputs.EntityId;
import com.teambrain.agents.internal.tools.Inputs.EntityQuery;
import com.teambrain.agents.internal.tools.Inputs.Query;
import com.teambrain.agents.internal.tools.Inputs.TwoDocuments;
import com.teambrain.agents.internal.tools.SearchDocuments.Hits;
import com.teambrain.agents.internal.tools.SearchEntities.Entities;
import com.teambrain.answers.AnswerService;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.json.JsonMapper;

/**
 * Turns a request into a plan: an intent and the tool calls to make, in order. The planner is
 * deterministic (rules over the request text, like the graph extractor): the same request always
 * gets the same tools, tests can check it, and nothing a document says can change which tools run
 * or what they're given. Later calls take their ids from earlier results (the project found, the
 * incident's entity), never free text from documents. The model's job is the final answer.
 */
public final class Planner {

    public enum Intent {
        QUESTION, COUNT, SUMMARIZE, FIND_EXPERTS, OWNERSHIP, TECHNOLOGY_USAGE, PROJECT_STATUS, INCIDENT, INVESTIGATE, COMPARE, CREATE_JIRA_ISSUE,
        DRAFT_SLACK_MESSAGE,
        /** chosen by the model planner from read-only tools (the rules didn't recognise the request) */
        PLANNED
    }

    /** Outputs so far, by tool name (the latest of each). */
    public static final class Results {
        private final Map<String, Object> byTool = new HashMap<>();

        public void put(String tool, Object output) {
            byTool.put(tool, output);
        }

        public <T> Optional<T> get(String tool, Class<T> type) {
            Object o = byTool.get(tool);
            return type.isInstance(o) ? Optional.of(type.cast(o)) : Optional.empty();
        }

        Optional<Entities> entities(String tool) {
            return get(tool, Entities.class).filter(e -> !e.entities().isEmpty());
        }
    }

    /** One planned call; {@code input} builds the tool's input from earlier results, or null to skip. */
    public record Call(String tool, Function<Results, Object> input) {
        static Call of(String tool, Object input) {
            return new Call(tool, r -> input);
        }
    }

    /** {@code subject}: what the request is about, with the question words removed ("the reporting pipeline"). */
    public record Plan(Intent intent, String subject, List<Call> calls, Payloads.ActionType action) {
        public boolean proposesAction() {
            return action != null;
        }
    }

    // an action only when the request asks for one: an instruction at its start ("Create a Jira task
    // for...", "Please draft a Slack message..."), never a question about the tool ("How do I log in
    // to Jira?", "Who should I send a message to?")
    private static final String POLITE = "^\\s*(?:(?:please|pls|kindly|can you|could you|would you|will you|go ahead and|let's|"
            + "i(?:'d| would) like you to|i want you to|i need you to|help me)\\s+)*";
    private static final Pattern JIRA = Pattern.compile("(?i)" + POLITE + "(?:(?:create|open|file|raise|log|make|add)\\b.{0,40}"
            + "\\b(?:jira|ticket|issue|task)\\b|(?:a\\s+|new\\s+)?jira (?:ticket|issue|task)\\b)");
    private static final Pattern SLACK = Pattern.compile("(?i)" + POLITE + "(?:draft|write|post|send|prepare|compose)\\b.{0,40}"
            + "\\b(?:slack|message|announcement|update)\\b");
    // "Who owns the slow checkout API?" is about ownership even though it says "slow"
    private static final Pattern OWNERSHIP_LEAD = Pattern.compile("(?i)^\\s*(?:who owns|which team owns|what team owns|"
            + "which team is responsible|who is responsible|who maintains|who leads|owner of)\\b");
    // a summary of a topic, from much more material than one answer reads ("Summarize everything about Atlas")
    private static final Pattern SUMMARY = Pattern.compile("(?i)" + POLITE + "(?:summari[sz]e|give me (?:a |an )?"
            + "(?:summary|overview|recap|rundown)|(?:write|prepare) (?:a |an )?(?:summary|overview)|overview of|recap|"
            + "tl;?dr|catch me up on|everything (?:we know|you know|there is to know)? ?about|what do we know about)\\b");
    private static final Pattern CHANNEL = Pattern.compile("#([a-z0-9][a-z0-9._-]{0,79})");
    private static final Pattern INCIDENT = Pattern.compile("(?i)\\b(incident|outage|rca|post-?mortem|root cause)\\b");
    private static final Pattern INVESTIGATE = Pattern.compile("(?i)\\b(investigate|why is|why are|why was|why were|delayed|delay|"
            + "slow|failing|broken|not working|root cause)\\b");
    private static final Pattern OWNERSHIP = Pattern.compile("(?i)\\b(who owns|owner of|owned by|responsible for|which team|what team|"
            + "who is responsible|who maintains|who leads)\\b");
    private static final Pattern STATUS = Pattern.compile("(?i)\\b(status|blockers?|blocking|blocked|progress|current state|"
            + "where are we|what is happening with)\\b");
    private static final Pattern USAGE = Pattern.compile("(?i)\\b(which|what)\\b.{0,30}\\b(teams?|projects?|services?)\\b.{0,30}\\b(use|uses|using|"
            + "rely on|relies on|depend on|depends on|built on|run on)\\b");
    private static final Pattern COMPARE = Pattern.compile("(?i)\\bcompare\\b\\s+(.+?)\\s+(?:with|and|to|versus|vs\\.?)\\s+(.+?)\\s*\\??$");
    private static final Pattern PROJECT = Pattern.compile("\\b[Pp]roject\\s+(\\p{Lu}[\\w-]+(?:\\s+\\p{Lu}[\\w-]+)?)");
    private static final Pattern SUBJECT_NOISE = Pattern.compile("(?i)^(?:please\\s+|can you\\s+|could you\\s+)?(?:investigate|find out|"
            + "tell me|explain|summari[sz]e(?: everything about| what we know about| all about)?|give me (?:a |an )?(?:summary|overview|"
            + "recap|rundown) of|overview of|catch me up on|everything (?:we know |you know )?about|what do we know about|what is|what are|what's|why is|why are|why was|who owns|who is|who are|who can help (?:me )?(?:with|debug|fix)?|"
            + "who worked on|who has worked on|who knows|who is familiar with|who is responsible for|which team owns|which teams? (?:are )?"
            + "us(?:e|es|ing)|find people who worked on|find people who|identify|create a jira (?:task|ticket|issue) for|create a jira "
            + "(?:task|ticket|issue) about|create a (?:ticket|task|issue) for|draft a slack message (?:to|for|about)|draft a message "
            + "(?:to|for|about))\\s+");
    private static final Pattern TAIL_NOISE = Pattern.compile("(?i)\\s+(?:and (?:identify|find|list|summari[sz]e|tell me|what|who|which|how)\\b.*|"
            + "is delayed|are delayed|was delayed|delayed|is (?:slow|failing|broken|down)|issue|problem|incident)$");
    private static final Pattern LEAD_NOISE = Pattern.compile("(?i)^(?:why|how|when|where)\\s+(?:is|are|was|were|does|do|did)?\\s*"
            // a channel the message goes to isn't the subject: "to #reporting about the delay"
            + "|(?i)^(?:to\\s+)?#[a-z0-9][a-z0-9._-]*\\s+(?:about|on|regarding)?\\s*");

    private Planner() {
    }

    /** {@link ModelPlanner}: the model's choice of read-only tools, parsed and constrained; empty for no plan. */
    public static Optional<Plan> fromModel(String reply, String request, JsonMapper json) {
        return ModelPlanner.parse(reply, subject(request), json);
    }

    public static String modelPlannerSystem() {
        return ModelPlanner.SYSTEM;
    }

    public static String modelPlannerPrompt(String request) {
        return ModelPlanner.prompt(request);
    }

    public static Plan plan(String request) {
        String q = request.strip();
        String subject = subject(q);
        Matcher m;
        if (JIRA.matcher(q).find()) {
            return new Plan(Intent.CREATE_JIRA_ISSUE, subject, gather(subject, q), Payloads.JIRA);
        }
        if (SLACK.matcher(q).find()) {
            return new Plan(Intent.DRAFT_SLACK_MESSAGE, subject, gather(subject, q), Payloads.SLACK);
        }
        if (SUMMARY.matcher(q).find() && !AnswerService.asksForPeople(q)) {
            return new Plan(Intent.SUMMARIZE, subject, List.of(), null);
        }
        if (CountParser.asksForCount(q)) {
            return new Plan(Intent.COUNT, subject, List.of(Call.of("CountDocuments",
                    CountParser.parse(q, ZonedDateTime.now(ZoneOffset.UTC)))), null);
        }
        if ((m = COMPARE.matcher(q)).find()) {
            String first = m.group(1).strip();
            String second = m.group(2).strip();
            return new Plan(Intent.COMPARE, first + " / " + second, List.of(
                    Call.of("SearchDocuments:first", new Query(first, 3)),
                    Call.of("SearchDocuments:second", new Query(second, 3)),
                    new Call("CompareDocuments", r -> {
                        var a = r.get("SearchDocuments:first", Hits.class).filter(h -> !h.hits().isEmpty());
                        var b = r.get("SearchDocuments:second", Hits.class).filter(h -> !h.hits().isEmpty());
                        return a.isPresent() && b.isPresent() ? new TwoDocuments(a.get().hits().getFirst().documentId(),
                                b.get().hits().getFirst().documentId()) : null;
                    })), null);
        }
        boolean people = AnswerService.asksForPeople(q);
        boolean incident = INCIDENT.matcher(q).find() && !OWNERSHIP_LEAD.matcher(q).find();
        boolean investigate = INVESTIGATE.matcher(q).find() && !OWNERSHIP_LEAD.matcher(q).find();
        if (incident) {
            var calls = new ArrayList<Call>();
            calls.add(Call.of("RetrieveIncident", new Query(subject, 6)));
            if (people || investigate) {
                calls.add(Call.of("FindExperts", new Query(q, 5)));
            }
            return new Plan(Intent.INCIDENT, subject, calls, null);
        }
        if (investigate) {
            var calls = new ArrayList<Call>();
            calls.add(Call.of("SearchDocuments", new Query(subject, 8)));
            calls.add(Call.of("RetrieveIncident", new Query(subject, 4)));
            calls.add(Call.of("SearchProjects", new Query(subject, 3)));
            calls.add(new Call("SummarizeProject", r -> r.entities("SearchProjects").map(e -> new EntityId(e.entities().getFirst().id()))
                    .orElse(null)));
            calls.add(Call.of("FindExperts", new Query(q, 5)));
            return new Plan(Intent.INVESTIGATE, subject, calls, null);
        }
        if (USAGE.matcher(q).find()) {
            return new Plan(Intent.TECHNOLOGY_USAGE, subject, List.of(
                    Call.of("SearchEntities", new EntityQuery(subject, "TECHNOLOGY", 3)),
                    new Call("ExploreKnowledgeGraph", r -> r.entities("SearchEntities").map(e -> new EntityId(e.entities().getFirst().id()))
                            .orElse(null)),
                    Call.of("SearchDocuments", new Query(q, 6))), null);
        }
        if (OWNERSHIP.matcher(q).find() || (people && PROJECT.matcher(q).find() && STATUS.matcher(q).find())) {
            var calls = new ArrayList<Call>();
            calls.add(Call.of("SearchProjects", new Query(subject, 3)));
            calls.add(new Call("SummarizeProject", r -> r.entities("SearchProjects").map(e -> new EntityId(e.entities().getFirst().id()))
                    .orElse(null)));
            calls.add(Call.of("SearchDocuments", new Query(q, 6)));
            if (people) {
                calls.add(Call.of("FindExperts", new Query(q, 5)));
            }
            return new Plan(Intent.OWNERSHIP, subject, calls, null);
        }
        if (people) {
            return new Plan(Intent.FIND_EXPERTS, subject, List.of(Call.of("FindExperts", new Query(q, 5))), null);
        }
        if (STATUS.matcher(q).find() && PROJECT.matcher(q).find()) {
            return new Plan(Intent.PROJECT_STATUS, subject, List.of(
                    Call.of("SearchProjects", new Query(subject, 3)),
                    new Call("SummarizeProject", r -> r.entities("SearchProjects").map(e -> new EntityId(e.entities().getFirst().id()))
                            .orElse(null)),
                    Call.of("SearchDocuments", new Query(q, 8))), null);
        }
        return new Plan(Intent.QUESTION, subject, List.of(), null);
    }

    // evidence for a proposal: what's written about the subject, and any incident
    private static List<Call> gather(String subject, String request) {
        var calls = new ArrayList<Call>();
        calls.add(Call.of("SearchDocuments", new Query(subject, 6)));
        calls.add(Call.of("RetrieveIncident", new Query(subject, 3)));
        calls.add(Call.of("SearchProjects", new Query(subject, 3)));
        calls.add(new Call("SummarizeProject", r -> r.entities("SearchProjects").map(e -> new EntityId(e.entities().getFirst().id()))
                .orElse(null)));
        return calls;
    }

    /** The channel named in a request ("post to #platform"), if any. */
    public static Optional<String> channel(String request) {
        Matcher m = CHANNEL.matcher(request.toLowerCase(Locale.ROOT));
        return m.find() ? Optional.of("#" + m.group(1)) : Optional.empty();
    }

    /** What the request is about, with question words removed; the whole request when nothing is left. */
    static String subject(String request) {
        String s = request.strip().replaceAll("\\s+", " ").replaceAll("[?.!]+$", "").strip();
        String before;
        do {
            before = s;
            s = SUBJECT_NOISE.matcher(s).replaceFirst("");
            s = LEAD_NOISE.matcher(s).replaceFirst("");
            s = TAIL_NOISE.matcher(s).replaceFirst("");
            s = s.replaceFirst("(?i)^(?:the|our|a|an)\\s+", "").strip();
        } while (!s.equals(before) && !s.isEmpty());
        return s.isEmpty() ? request.strip() : s;
    }

    static Optional<EntityId> explored(Results r) {
        return r.get("ExploreKnowledgeGraph", Exploration.class).filter(Exploration::found).map(e -> new EntityId(e.entity().id()));
    }

    static Optional<DocumentId> firstHit(Results r, String tool) {
        return r.get(tool, Hits.class).filter(h -> !h.hits().isEmpty()).map(h -> new DocumentId(h.hits().getFirst().documentId(), null));
    }
}
