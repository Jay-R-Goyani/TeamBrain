package com.teambrain.answers;

import com.teambrain.answers.ChatProvider.Source;
import com.teambrain.answers.internal.CitationValidator;
import com.teambrain.answers.internal.ConversationRepository.Message;
import com.teambrain.answers.internal.ConversationRepository;
import com.teambrain.answers.internal.DraftFilter;
import com.teambrain.answers.internal.InjectionGuard;
import com.teambrain.answers.internal.PromptBuilder;
import com.teambrain.graph.ExpertFinder.Expert;
import com.teambrain.graph.ExpertFinder;
import com.teambrain.graph.Strength;
import com.teambrain.graph.KnowledgeGraph;
import com.teambrain.permissions.CurrentUsers.CurrentUser;
import com.teambrain.search.SearchService.Evidence;
import com.teambrain.search.SearchService.PassageAddress;
import com.teambrain.search.SearchService;
import com.teambrain.shared.Traces;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Question → permission-aware retrieval → prompt → model → citation validation → stored answer.
 *
 * <p>The model only ever sees passages that passed both permission checks for this user, and
 * only the user's own earlier questions (never earlier answers, which may cite documents the user
 * has since lost access to). Nothing is shown as an answer unless it cites at least one of the
 * passages it was given.
 */
@Service
public class AnswerService {

    private static final Logger log = LoggerFactory.getLogger(AnswerService.class);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ISO_LOCAL_DATE.withZone(ZoneOffset.UTC);
    public static final String NOT_ENOUGH = "I couldn't find enough information in the sources you have access to "
            + "to answer that. Try rephrasing, or search for the document directly.";
    public static final String UNAVAILABLE = "The answer service is unavailable right now. Search still works; "
            + "please try again shortly.";
    public static final String HIDDEN = "This answer is hidden because one or more of its sources is no longer "
            + "available to you.";

    // "who knows Kafka?", "who worked on Atlas?", "who can help with…", "our Kubernetes expert"
    private static final Pattern PEOPLE = Pattern.compile("(?i)\\bwho(?:m)?\\b[^?]*\\b(?:knows?|worked|works|working|"
            + "can help|could help|owns?|owned|leads?|led|built|maintains?|understands?|has experience|is responsible|"
            + "should i (?:ask|contact|talk to|message|email|reach out to|send (?:a message|this|it) to)|can i ask|to ask|to contact)\\b|\\b(?:experts?|best person|go-to person|"
            + "point of contact|people who)\\b");
    private static final int EXPERT_EVIDENCE = 6;
    private static final Pattern OWNERSHIP = Pattern.compile("(?i)\\b(who owns|owner of|owned by|which team owns|what team owns|"
            + "who is responsible for|who maintains)\\b");
    // prompt parts besides the sources: an earlier question, and TeamBrain's own notes
    private static final int EARLIER_CHARS = 400;
    private static final int NOTES_CHARS = 3000;
    private static final Duration GENERATION_WAIT = Duration.ofSeconds(20);

    private final SearchService search;
    private final ExpertFinder experts;
    private final KnowledgeGraph graph;
    private final ChatProvider provider;
    private final ConversationRepository conversations;
    private final AnswerProperties props;
    private final MeterRegistry meters;
    private final Clock clock;
    private final ExecutorService models = Executors.newVirtualThreadPerTaskExecutor();
    // model calls in flight on this instance, across users: per-user rate limits alone don't bound it
    private final Semaphore generations;
    private final AiUsage usage;
    private final Traces traces;

    @PreDestroy
    void close() {
        models.shutdownNow();
    }

    public AnswerService(SearchService search, ExpertFinder experts, KnowledgeGraph graph, ChatProvider provider,
            ConversationRepository conversations, AnswerProperties props, MeterRegistry meters, Clock clock) {
        this(search, experts, graph, provider, conversations, props, meters, clock, null, Traces.NOOP);
    }

    @Autowired
    public AnswerService(SearchService search, ExpertFinder experts, KnowledgeGraph graph, ChatProvider provider,
            ConversationRepository conversations, AnswerProperties props, MeterRegistry meters, Clock clock,
            AiUsage usage, Traces traces) {
        this.usage = usage;
        this.traces = traces;
        this.generations = new Semaphore(props.maxConcurrentGenerations(), true);
        this.search = search;
        this.experts = experts;
        this.graph = graph;
        this.provider = provider;
        this.conversations = conversations;
        this.props = props;
        this.meters = meters;
        this.clock = clock;
    }

    public enum Status {
        ANSWERED, INSUFFICIENT_EVIDENCE, ERROR
    }

    /** {@code experts}: people the answer is about, for questions like "who knows Kafka?" (empty otherwise). */
    public record Answer(UUID conversationId, UUID messageId, Status status, String text, List<Citation> citations,
            String model, long latencyMs, List<Expert> experts) {
    }

    /** Streaming callbacks: progress, then raw text pieces as the model writes them. */
    public interface Listener {
        Listener NONE = new Listener() {
        };

        default void stage(String stage) {
        }

        default void delta(String text) {
        }
    }

    public static class NotFound extends RuntimeException {
        public NotFound(String what) {
            super(what + " not found");
        }
    }

    /** Every model slot on this instance is taken; the caller should try again shortly (HTTP 429). */
    public static class Busy extends RuntimeException {
        public Busy() {
            super("TeamBrain is answering many questions right now; try again in a moment");
        }
    }

    public static class InvalidQuestion extends RuntimeException {
        public InvalidQuestion() {
            super("question must be 1-2000 characters");
        }
    }

    /**
     * What an agent gathered with its tools before asking for an answer: passages to put in front of
     * the model first (already permission-checked by the tools, and checked again here), notes about
     * what the tools found (shown to the model as context, never as a source to cite), and, for people
     * questions, the ranked people it found instead of a fresh Expert Finder run.
     */
    public record Gathered(List<PassageAddress> passages, String notes, ExpertFinder.Result people, String focus,
            Computed computed) {
        public static final Gathered NONE = new Gathered(List.of(), null, null, null, null);

        public Gathered {
            passages = passages == null ? List.of() : List.copyOf(passages);
        }

        /** {@code focus}: the question to retrieve for and answer when the request itself is a task ("create a ticket for…"). */
        public Gathered(List<PassageAddress> passages, String notes, ExpertFinder.Result people, String focus) {
            this(passages, notes, people, focus, null);
        }

        public Gathered(List<PassageAddress> passages, String notes, ExpertFinder.Result people) {
            this(passages, notes, people, null, null);
        }
    }

    /**
     * An answer TeamBrain computed itself (a count over the documents the user can read), so no model
     * writes it: the text is stored as is, and {@code examples} (permission-checked again here) become its
     * citations. Numbers from a count aren't in any passage, so the model path would rightly drop them.
     */
    public record Computed(String text, List<PassageAddress> examples) {
        public Computed {
            examples = examples == null ? List.of() : List.copyOf(examples);
        }
    }

    /** The model name recorded for computed answers. */
    public static final String COMPUTED_MODEL = "computed (no model)";

    public Answer ask(CurrentUser user, String question, UUID conversationId, Listener listener) {
        return ask(user, question, conversationId, listener, Gathered.NONE);
    }

    public Answer ask(CurrentUser user, String question, UUID conversationId, Listener listener, Gathered gathered) {
        try (var step = traces.step("answer").tag("answer.kind", gathered == Gathered.NONE ? "answer"
                : gathered.computed() != null ? "computed" : "agent")) {
            return traced(step, () -> answer(user, question, conversationId, listener, gathered, step));
        }
    }

    // the outcome of an answer on its span; a failure is recorded by class name only
    private static Answer traced(Traces.Step step, java.util.function.Supplier<Answer> work) {
        try {
            var answer = work.get();
            step.tag("answer.status", answer.status().name().toLowerCase()).tag("answer.citations", answer.citations().size())
                    .tag("answer.model", answer.model()).tag("answer.latency_ms", answer.latencyMs());
            if (answer.status() == Status.ERROR) {
                step.fail("generation failed");
            }
            return answer;
        } catch (RuntimeException e) {
            step.fail(e);
            throw e;
        }
    }

    private Answer answer(CurrentUser user, String question, UUID conversationId, Listener listener, Gathered gathered,
            Traces.Step step) {
        long started = System.nanoTime();
        String q = question == null ? "" : question.strip();
        if (q.isEmpty() || q.length() > 2000) {
            throw new InvalidQuestion();
        }
        var tenantId = user.ref().tenantId();
        var userId = user.ref().userId();
        // a new conversation is only created once there is an answer to put in it
        UUID conversation = conversationId == null ? null
                : conversations.find(tenantId, userId, conversationId).map(c -> c.id())
                        .orElseThrow(() -> new NotFound("conversation"));
        var earlier = conversation == null ? List.<String>of() : earlierQuestions(tenantId, userId, conversation);
        Instant askedAt = clock.instant();
        // what is answered: the request, or the question an agent distilled from it (the request is still what's stored)
        String asked = gathered.focus() == null || gathered.focus().isBlank() ? q : gathered.focus().strip();

        listener.stage("retrieving");
        if (gathered.computed() != null) {
            return computed(user, q, conversation, askedAt, started, gathered.computed());
        }
        var retrieving = traces.step("retrieve").tag("retrieve.follow_up", !earlier.isEmpty());
        String retrieval = retrievalQuery(asked, earlier);
        // the graph adds evidence: for people questions the passages that rank the experts, for other
        // questions what it knows about the projects and technologies named; search fills the rest
        // a short follow-up to a people question ("Who knows Kafka?" → "and Redis?") is one too
        boolean followUp = !earlier.isEmpty() && !retrieval.equals(asked);
        boolean forPeople = asksForPeople(asked) || (followUp && asksForPeople(earlier.getLast()));
        ExpertFinder.Result people;
        ArrayList<Evidence> evidence;
        try (retrieving) {
            people = gathered.people() != null ? gathered.people() : forPeople ? experts(user, retrieval) : null;
            var found = new ArrayList<Evidence>(search.evidenceAt(user.ref(), gathered.passages()));
            if (people != null) {
                found.addAll(search.evidenceAt(user.ref(), evidenceOf(people.experts())));
            }
            // ownership ("Who owns Project Atlas?", "Which team owns...") is also a graph fact about the
            // project or service, which the people ranking alone doesn't carry
            if (people == null || OWNERSHIP.matcher(asked).find()) {
                try (var g = traces.step("graph context")) {
                    var context = graph.contextFor(user.ref(), retrieval, 3);
                    g.tag("graph.passages", context.size());
                    found.addAll(search.evidenceAt(user.ref(), context));
                }
            }
            found.addAll(search.evidence(user.ref(), retrieval, props.maxEvidence(), props.perDocument()));
            evidence = new ArrayList<>(budget(distinct(found)));
            retrieving.tag("retrieve.people", people != null).tag("retrieve.found", found.size())
                    .tag("retrieve.evidence", evidence.size());
        }
        var promptEarlier = earlier.stream().map(e -> clip(e, EARLIER_CHARS)).toList();
        var sources = new ArrayList<Source>();
        var byId = new LinkedHashMap<String, Evidence>();
        // the whole prompt (rules, sources with titles, notes, history) must fit the model's window:
        // drop the lowest-ranked passages until it does, rather than let the provider cut it silently
        while (true) {
            number(evidence, sources, byId);
            if (evidence.size() <= 1) {
                break;
            }
            var draft = PromptBuilder.build(user.tenantSlug(), asked, promptEarlier, sources,
                    clip(notes(people, byId, gathered.notes()), NOTES_CHARS));
            if (draft.systemPrompt().length() + draft.userPrompt().length() <= props.maxPromptChars()) {
                break;
            }
            evidence.removeLast();
        }
        step.tag("prompt.sources", sources.size());

        Status status;
        String text;
        var citations = new ArrayList<Citation>();
        String model = provider.model();
        if (sources.isEmpty()) {
            status = Status.INSUFFICIENT_EVIDENCE;
            text = NOT_ENOUGH;
        } else {
            listener.stage("generating");
            String notes = clip(notes(people, byId, gathered.notes()), NOTES_CHARS);
            var flagged = new ArrayList<String>();
            evidence.forEach(e -> {
                flagged.addAll(InjectionGuard.flagged(e.text()));
                flagged.addAll(InjectionGuard.flagged(Objects.toString(e.title(), "") + ". " + Objects.toString(e.section(), "")));
            });
            if (notes != null) {
                // notes repeat entity names and titles taken from documents
                flagged.addAll(InjectionGuard.flagged(notes));
            }
            var draft = new DraftFilter(flagged, listener::delta);
            String purpose = gathered == Gathered.NONE ? "answer" : "agent";
            var grounding = PromptBuilder.build(user.tenantSlug(), asked, promptEarlier, sources, notes);
            step.tag("prompt.chars", grounding.systemPrompt().length() + grounding.userPrompt().length())
                    .tag("prompt.flagged", flagged.size());
            acquireGeneration();
            var call = new ModelCall(purpose, grounding);
            Future<ChatProvider.Completion> generation;
            try {
                generation = models.submit(traces.wrap(() -> {
                    try {
                        var completion = provider.complete(grounding, call.timing(draft::accept));
                        draft.finish();
                        return completion;
                    } finally {
                        generations.release();
                    }
                }));
            } catch (RuntimeException e) {
                generations.release();
                call.close("rejected");
                throw e;
            }
            try {
                // the whole generation has a deadline: a stalled stream can't hold the request forever
                var completion = generation.get(props.timeout().toMillis(), TimeUnit.MILLISECONDS);
                call.completed(completion);
                call.close("ok");
                if (usage != null) {
                    usage.record(tenantId, userId, purpose, model, completion.usage(), call.elapsedMs());
                }
                String raw = completion.text();
                // drop any restated injected instruction before validating what's left
                String scrubbed = InjectionGuard.scrub(raw == null ? "" : raw, flagged);
                if (!scrubbed.equals(raw)) {
                    meters.counter("teambrain.answers.injection_scrubbed").increment();
                    step.tag("validation.injection_scrubbed", true);
                }
                var shown = new LinkedHashMap<String, String>();
                byId.forEach((id, e) -> shown.put(id, Objects.toString(e.title(), "") + "\n" + Objects.toString(e.section(), "") + "\n" + e.text()));
                var validated = CitationValidator.validate(scrubbed, shown);
                step.tag("validation.invalid_citations", validated.droppedMarkers())
                        .tag("validation.unsupported_figures", validated.droppedFigures())
                        .tag("validation.unsupported_claims", validated.droppedClaims())
                        .tag("validation.corrected_citations", validated.correctedCitations())
                        .tag("validation.insufficient", validated.insufficient());
                if (validated.droppedMarkers() > 0) {
                    meters.counter("teambrain.answers.invalid_citations").increment(validated.droppedMarkers());
                }
                if (validated.droppedFigures() > 0) {
                    meters.counter("teambrain.answers.unsupported_figures").increment(validated.droppedFigures());
                }
                if (validated.droppedClaims() > 0) {
                    meters.counter("teambrain.answers.unsupported_claims").increment(validated.droppedClaims());
                }
                if (validated.correctedCitations() > 0) {
                    meters.counter("teambrain.answers.corrected_citations").increment(validated.correctedCitations());
                }
                if (validated.insufficient()) {
                    status = Status.INSUFFICIENT_EVIDENCE;
                    text = NOT_ENOUGH;
                } else {
                    status = Status.ANSWERED;
                    text = renumber(validated.text(), validated.citedIds(), byId, citations);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                generation.cancel(true);
                call.close("cancelled");
                status = Status.ERROR;
                text = UNAVAILABLE;
            } catch (TimeoutException | ExecutionException | RuntimeException e) {
                generation.cancel(true);
                Throwable cause = e instanceof ExecutionException ee ? ee.getCause() : e;
                call.close(e instanceof TimeoutException ? "timeout" : cause.getClass().getSimpleName());
                log.warn("Answer generation failed ({}): {}", model, cause.getClass().getSimpleName());
                meters.counter("teambrain.answers.errors", "model", model).increment();
                status = Status.ERROR;
                text = UNAVAILABLE;
            } finally {
                call.close("ok");
            }
        }
        long latency = (System.nanoTime() - started) / 1_000_000;
        if (conversation == null) {
            conversation = conversations.create(tenantId, userId, q);
        }
        conversations.addMessage(tenantId, conversation, "user", q, null, List.of(), List.of(), List.of(), null, null,
                askedAt);
        // cards only for people with real evidence, and few of them: a long list of weak matches reads as noise
        List<Expert> named = people == null || status == Status.ERROR ? List.of() : people.experts().stream()
                .filter(x -> x.strength() != Strength.LIMITED).limit(3).toList();
        var shown = new LinkedHashSet<UUID>();
        evidence.forEach(e -> shown.add(e.documentId()));
        named.forEach(x -> x.reasons().forEach(r -> shown.add(r.documentId())));
        UUID messageId = conversations.addMessage(tenantId, conversation, "assistant", text,
                status.name().toLowerCase(), citations, List.copyOf(shown), named, model, (int) latency, clock.instant());
        meters.timer("teambrain.answers", "status", status.name().toLowerCase())
                .record(Duration.ofMillis(latency));
        return new Answer(conversation, messageId, status, text, citations, model, latency, named);
    }

    /** Passages a summary may read, and how many model calls (batches) it may make to read them. */
    static final int SUMMARY_PASSAGES = 40;
    static final int SUMMARY_PER_DOCUMENT = 3;
    static final int SUMMARY_BATCHES = 5;

    /**
     * A thorough summary of a topic, from far more material than one answer's eight passages: up to
     * {@link #SUMMARY_PASSAGES} authorized passages are read in batches that each fit the model's window,
     * each batch's notes are checked like an answer (injection scrub, citation validation against that
     * batch), and the checked notes are combined into one summary, validated again against every passage.
     * If the combining step fails validation, the checked notes themselves are the answer.
     */
    public Answer summarize(CurrentUser user, String request, String topic, UUID conversationId, Listener listener) {
        try (var step = traces.step("summary").tag("answer.kind", "summary")) {
            return traced(step, () -> summary(user, request, topic, conversationId, listener, step));
        }
    }

    private Answer summary(CurrentUser user, String request, String topic, UUID conversationId, Listener listener,
            Traces.Step step) {
        long started = System.nanoTime();
        String q = request == null ? "" : request.strip();
        if (q.isEmpty() || q.length() > 2000) {
            throw new InvalidQuestion();
        }
        String about = topic == null || topic.isBlank() ? q : topic.strip();
        var tenantId = user.ref().tenantId();
        var userId = user.ref().userId();
        UUID conversation = conversationId == null ? null
                : conversations.find(tenantId, userId, conversationId).map(c -> c.id())
                        .orElseThrow(() -> new NotFound("conversation"));
        Instant askedAt = clock.instant();
        listener.stage("retrieving");
        ArrayList<Evidence> evidence;
        try (var retrieving = traces.step("retrieve")) {
            evidence = new ArrayList<>(distinct(search.evidence(user.ref(), about, SUMMARY_PASSAGES, SUMMARY_PER_DOCUMENT)));
            retrieving.tag("retrieve.evidence", evidence.size());
        }
        var sources = new ArrayList<Source>();
        var byId = new LinkedHashMap<String, Evidence>();
        number(evidence, sources, byId);
        var shown = new LinkedHashMap<String, String>();
        byId.forEach((id, e) -> shown.put(id, Objects.toString(e.title(), "") + "\n" + Objects.toString(e.section(), "")
                + "\n" + e.text()));
        var flagged = new ArrayList<String>();
        evidence.forEach(e -> {
            flagged.addAll(InjectionGuard.flagged(e.text()));
            flagged.addAll(InjectionGuard.flagged(Objects.toString(e.title(), "") + ". " + Objects.toString(e.section(), "")));
        });

        Status status;
        String text;
        var citations = new ArrayList<Citation>();
        String model = provider.model();
        String batchQuestion = "Summarize what these sources say about: " + about;
        try {
            var notes = new ArrayList<String>();
            if (!sources.isEmpty()) {
                listener.stage("generating");
                var batches = batches(user.tenantSlug(), batchQuestion, sources);
                step.tag("summary.passages", sources.size()).tag("summary.batches", batches.size());
                for (var batch : batches) {
                    var part = new LinkedHashMap<String, String>();
                    batch.forEach(src -> part.put(src.id(), shown.get(src.id())));
                    String raw = generate(PromptBuilder.build(user.tenantSlug(), batchQuestion, List.of(), batch, null, true),
                            tenantId, userId);
                    var checked = CitationValidator.validate(InjectionGuard.scrub(raw, flagged), part);
                    if (!checked.insufficient()) {
                        notes.add(checked.text());
                    }
                }
            }
            if (notes.isEmpty()) {
                status = Status.INSUFFICIENT_EVIDENCE;
                text = NOT_ENOUGH;
            } else {
                CitationValidator.Validated result = CitationValidator.validate(String.join("\n\n", notes), shown);
                if (notes.size() > 1) {
                    // combine: the checked notes are the material (as sources N1..Nk), then everything is validated
                    // against the original passages, which also re-attaches each sentence to the passage behind it
                    var parts = new ArrayList<Source>();
                    for (int i = 0; i < notes.size(); i++) {
                        parts.add(new Source("N" + (i + 1), "Notes on part " + (i + 1) + " of the material", null, null,
                                notes.get(i)));
                    }
                    step.tag("summary.combined", true);
                    String raw = generate(PromptBuilder.build(user.tenantSlug(), "Combine these notes into one summary of: "
                            + about + ". Keep each fact's [S…] source markers exactly as written.", List.of(), parts, null,
                            true), tenantId, userId);
                    var combined = CitationValidator.validate(InjectionGuard.scrub(raw, flagged), shown);
                    if (!combined.insufficient()) {
                        result = combined;
                    }
                }
                if (result.insufficient()) {
                    status = Status.INSUFFICIENT_EVIDENCE;
                    text = NOT_ENOUGH;
                } else {
                    status = Status.ANSWERED;
                    text = renumber(result.text(), result.citedIds(), byId, citations);
                }
            }
        } catch (Busy e) {
            throw e;
        } catch (RuntimeException e) {
            log.warn("Summary generation failed ({}): {}", model, e.getClass().getSimpleName());
            meters.counter("teambrain.answers.errors", "model", model).increment();
            status = Status.ERROR;
            text = UNAVAILABLE;
            citations.clear();
        }
        long latency = (System.nanoTime() - started) / 1_000_000;
        if (conversation == null) {
            conversation = conversations.create(tenantId, userId, q);
        }
        conversations.addMessage(tenantId, conversation, "user", q, null, List.of(), List.of(), List.of(), null, null,
                askedAt);
        var documents = new LinkedHashSet<UUID>();
        evidence.forEach(e -> documents.add(e.documentId()));
        UUID messageId = conversations.addMessage(tenantId, conversation, "assistant", text,
                status.name().toLowerCase(), citations, List.copyOf(documents), List.of(), model, (int) latency,
                clock.instant());
        meters.timer("teambrain.answers", "status", status.name().toLowerCase()).record(Duration.ofMillis(latency));
        return new Answer(conversation, messageId, status, text, citations, model, latency, List.of());
    }

    // passages in rank order, cut into batches that each fit the prompt budget (at most SUMMARY_BATCHES)
    private List<List<Source>> batches(String tenant, String question, List<Source> sources) {
        var out = new ArrayList<List<Source>>();
        var current = new ArrayList<Source>();
        for (var src : sources) {
            current.add(src);
            var g = PromptBuilder.build(tenant, question, List.of(), current, null, true);
            if (current.size() > 1 && g.systemPrompt().length() + g.userPrompt().length() > props.maxPromptChars()) {
                current.removeLast();
                out.add(List.copyOf(current));
                current = new ArrayList<>(List.of(src));
                if (out.size() == SUMMARY_BATCHES) {
                    return out;
                }
            }
        }
        if (!current.isEmpty() && out.size() < SUMMARY_BATCHES) {
            out.add(List.copyOf(current));
        }
        return out;
    }

    // one model call under the instance's concurrency limit and the answer timeout; usage is recorded
    private String generate(ChatProvider.Grounding grounding, UUID tenantId, UUID userId) {
        return generate(grounding, tenantId, userId, "summary");
    }

    /**
     * A short model call that isn't an answer (no sources, nothing stored): the agent's model planner.
     * Same concurrency limit, timeout and usage accounting as answers.
     */
    public String instruct(CurrentUser user, String system, String prompt) {
        return generate(new ChatProvider.Grounding(system, prompt, prompt, List.of()), user.ref().tenantId(),
                user.ref().userId(), "planner");
    }

    /** Whether a real model writes answers (false for the extractive provider, which can't plan). */
    public boolean usesModel() {
        return !"extractive".equals(props.provider());
    }

    private String generate(ChatProvider.Grounding grounding, UUID tenantId, UUID userId, String purpose) {
        acquireGeneration();
        var call = new ModelCall(purpose, grounding);
        Future<ChatProvider.Completion> generation;
        try {
            generation = models.submit(traces.wrap(() -> {
                try {
                    return provider.complete(grounding, call.timing(delta -> {
                    }));
                } finally {
                    generations.release();
                }
            }));
        } catch (RuntimeException e) {
            generations.release();
            call.close("rejected");
            throw e;
        }
        try {
            var completion = generation.get(props.timeout().toMillis(), TimeUnit.MILLISECONDS);
            call.completed(completion);
            call.close("ok");
            if (usage != null) {
                usage.record(tenantId, userId, purpose, provider.model(), completion.usage(), call.elapsedMs());
            }
            return completion.text() == null ? "" : completion.text();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            generation.cancel(true);
            call.close("cancelled");
            throw new IllegalStateException("interrupted");
        } catch (TimeoutException | ExecutionException e) {
            generation.cancel(true);
            call.close(e instanceof TimeoutException ? "timeout"
                    : ((ExecutionException) e).getCause().getClass().getSimpleName());
            throw new IllegalStateException(e.getClass().getSimpleName());
        } finally {
            call.close("ok");
        }
    }

    /**
     * One model call as a span ({@code llm call}: model, purpose, prompt size, tokens, time to first token,
     * outcome) and as the {@code teambrain.llm.call} / {@code teambrain.llm.first_token} timers. Opened and
     * closed on the request's thread; the provider runs inside it on a model thread. The first
     * {@link #close(String)} decides the outcome; later ones do nothing.
     */
    private final class ModelCall {

        private final Traces.Step step;
        private final String purpose;
        private final String model = provider.model();
        private final long started = System.nanoTime();
        private volatile long firstToken;
        private boolean closed;

        ModelCall(String purpose, ChatProvider.Grounding grounding) {
            this.purpose = purpose;
            this.step = traces.step("llm call").tag("llm.model", model).tag("llm.purpose", purpose)
                    .tag("llm.sources", grounding.sources().size())
                    .tag("llm.prompt_chars", grounding.systemPrompt().length() + grounding.userPrompt().length());
        }

        Consumer<String> timing(Consumer<String> delta) {
            return piece -> {
                if (firstToken == 0 && piece != null && !piece.isEmpty()) {
                    firstToken = System.nanoTime();
                }
                delta.accept(piece);
            };
        }

        void completed(ChatProvider.Completion completion) {
            var used = completion.usage();
            step.tag("llm.prompt_tokens", used.promptTokens()).tag("llm.completion_tokens", used.completionTokens())
                    .tag("llm.tokens_estimated", used.estimated())
                    .tag("llm.completion_chars", completion.text() == null ? 0 : completion.text().length());
        }

        long elapsedMs() {
            return (System.nanoTime() - started) / 1_000_000;
        }

        void close(String outcome) {
            if (closed) {
                return;
            }
            closed = true;
            long elapsed = System.nanoTime() - started;
            if (firstToken != 0) {
                long ttft = firstToken - started;
                step.tag("llm.first_token_ms", ttft / 1_000_000);
                meters.timer("teambrain.llm.first_token", "model", model, "purpose", purpose)
                        .record(Duration.ofNanos(ttft));
            }
            step.tag("llm.outcome", outcome);
            if (!"ok".equals(outcome)) {
                step.fail(outcome);
            }
            meters.timer("teambrain.llm.call", "model", model, "purpose", purpose, "outcome", outcome)
                    .record(Duration.ofNanos(elapsed));
            step.close();
        }
    }

    // people questions: the Expert Finder's ranking, as its own step
    private ExpertFinder.Result experts(CurrentUser user, String retrieval) {
        try (var step = traces.step("expert finder")) {
            var result = experts.find(user.ref(), retrieval, 5);
            step.tag("experts.found", result.experts().size());
            return result;
        }
    }

    private Answer computed(CurrentUser user, String q, UUID conversationId, Instant askedAt, long started,
            Computed computed) {
        var tenantId = user.ref().tenantId();
        var userId = user.ref().userId();
        var citations = new ArrayList<Citation>();
        var shown = new LinkedHashSet<UUID>();
        var seen = new HashSet<UUID>();
        var markers = new StringBuilder();
        for (var e : search.evidenceAt(user.ref(), computed.examples())) {
            if (!seen.add(e.documentId())) {
                continue;
            }
            int n = citations.size() + 1;
            String snippet = e.text().length() > 300 ? e.text().substring(0, 297) + "..." : e.text();
            citations.add(new Citation(n, e.documentId(), e.passage(), e.title(), e.url(), e.source(), e.section(), snippet,
                    e.docType(), e.updatedAt()));
            shown.add(e.documentId());
            markers.append(" [").append(n).append(']');
        }
        String text = computed.text().strip() + (citations.isEmpty() ? "" : "\n\nRecent examples:" + markers);
        try (var step = traces.step("computed answer")) {
            step.tag("computed.examples", citations.size()).tag("llm.model", COMPUTED_MODEL);
        }
        long latency = (System.nanoTime() - started) / 1_000_000;
        UUID conversation = conversationId != null ? conversationId : conversations.create(tenantId, userId, q);
        conversations.addMessage(tenantId, conversation, "user", q, null, List.of(), List.of(), List.of(), null, null,
                askedAt);
        UUID messageId = conversations.addMessage(tenantId, conversation, "assistant", text,
                Status.ANSWERED.name().toLowerCase(), citations, List.copyOf(shown), List.of(), COMPUTED_MODEL,
                (int) latency, clock.instant());
        meters.timer("teambrain.answers", "status", "computed").record(Duration.ofMillis(latency));
        return new Answer(conversation, messageId, Status.ANSWERED, text, citations, COMPUTED_MODEL, latency, List.of());
    }

    public record ConversationView(UUID id, String title, Instant createdAt, Instant updatedAt, List<Message> messages) {
    }

    /** Whether this conversation exists and belongs to the user (nothing else is revealed). */
    public boolean owns(CurrentUser user, UUID conversationId) {
        return conversations.find(user.ref().tenantId(), user.ref().userId(), conversationId).isPresent();
    }

    /**
     * A conversation with every cited document re-checked now. An answer citing anything the user
     * can no longer read is hidden entirely (its text may repeat what that document said).
     */
    public Optional<ConversationView> conversation(CurrentUser user, UUID id) {
        var tenantId = user.ref().tenantId();
        var userId = user.ref().userId();
        return conversations.find(tenantId, userId, id).map(c -> {
            var messages = conversations.messages(tenantId, userId, id);
            // everything the model saw for each answer, cited or not, must still be readable
            var used = new HashSet<UUID>();
            messages.forEach(m -> {
                m.citations().forEach(ci -> used.add(ci.documentId()));
                used.addAll(m.evidence());
            });
            var readable = search.stillReadable(user.ref(), used);
            var out = new ArrayList<Message>();
            for (var m : messages) {
                boolean revoked = m.citations().stream().anyMatch(ci -> !readable.contains(ci.documentId()))
                        || m.evidence().stream().anyMatch(doc -> !readable.contains(doc));
                out.add(revoked ? new Message(m.id(), m.role(), HIDDEN, m.status(), List.of(), m.model(), m.latencyMs(),
                        m.createdAt(), List.of(), List.of()) : withoutEvidence(m));
            }
            return new ConversationView(c.id(), c.title(), c.createdAt(), c.updatedAt(), out);
        });
    }

    // which documents were used is internal: the client gets the citations
    private static Message withoutEvidence(Message m) {
        return new Message(m.id(), m.role(), m.content(), m.status(), m.citations(), m.model(), m.latencyMs(),
                m.createdAt(), List.of(), m.experts());
    }

    public List<ConversationRepository.Conversation> conversations(CurrentUser user, int limit) {
        return conversations.list(user.ref().tenantId(), user.ref().userId(), Math.min(Math.max(limit, 1), 100));
    }

    public Optional<ConversationRepository.Conversation> rename(CurrentUser user, UUID id, String title) {
        return conversations.rename(user.ref().tenantId(), user.ref().userId(), id, title.strip());
    }

    public boolean delete(CurrentUser user, UUID id) {
        return conversations.delete(user.ref().tenantId(), user.ref().userId(), id);
    }

    /** One citation of one of the user's answers, if its document is still readable. */
    public Optional<Citation> citation(CurrentUser user, UUID messageId, int n) {
        return conversations.message(user.ref().tenantId(), user.ref().userId(), messageId)
                .flatMap(m -> m.citations().stream().filter(c -> c.n() == n).findFirst())
                .filter(c -> !search.stillReadable(user.ref(), List.of(c.documentId())).isEmpty());
    }

    public void feedback(CurrentUser user, UUID messageId, String rating, String reason, String comment) {
        var message = conversations.message(user.ref().tenantId(), user.ref().userId(), messageId)
                .filter(m -> m.role().equals("assistant"))
                .orElseThrow(() -> new NotFound("answer"));
        conversations.feedback(user.ref().tenantId(), user.ref().userId(), message.id(), rating, reason, comment);
        meters.counter("teambrain.answers.feedback", "rating", rating).increment();
    }

    @Scheduled(cron = "${teambrain.answers.retention-cron:0 30 3 * * *}")
    void purge() {
        int n = conversations.purgeOlderThan(clock.instant().minus(props.retention()));
        if (n > 0) {
            log.info("Deleted {} conversations older than {}", n, props.retention());
        }
    }

    private List<String> earlierQuestions(UUID tenantId, UUID userId, UUID conversation) {
        var questions = conversations.messages(tenantId, userId, conversation).stream()
                .filter(m -> m.role().equals("user")).map(Message::content).toList();
        return questions.subList(Math.max(0, questions.size() - props.historyTurns()), questions.size());
    }

    // a short follow-up ("and for contractors?") is searched together with the previous question:
    // the follow-up first and the earlier question shortened, so a long earlier question can't push
    // the follow-up's own words out of the (length-limited) search query
    static String retrievalQuery(String question, List<String> earlier) {
        if (earlier.isEmpty() || question.split("\\s+").length > 8) {
            return question;
        }
        return question + " " + clip(earlier.getLast(), EARLIER_CHARS);
    }

    /** "Who knows Kafka?", "who worked on Atlas?", "our Kubernetes expert": answered with the Expert Finder. */
    public static boolean asksForPeople(String question) {
        return PEOPLE.matcher(question).find();
    }

    // the passages behind the experts' strongest reasons, best expert first
    private static List<PassageAddress> evidenceOf(List<Expert> experts) {
        var out = new LinkedHashSet<PassageAddress>();
        for (var x : experts) {
            for (var r : x.reasons()) {
                if (r.passage() != null && out.size() < EXPERT_EVIDENCE) {
                    out.add(new PassageAddress(r.documentId(), r.passage()));
                }
            }
        }
        return List.copyOf(out);
    }

    // the same passage can come from the graph and from search
    private static List<Evidence> distinct(List<Evidence> evidence) {
        var seen = new HashSet<UUID>();
        return evidence.stream().filter(e -> seen.add(e.chunkId())).toList();
    }

    /** The ranked people, for the model to describe; each line points at the sources that back it. */
    private static String notes(ExpertFinder.Result people, Map<String, Evidence> byId, String gathered) {
        String ranked = peopleNotes(people, byId);
        if (gathered == null || gathered.isBlank()) {
            return ranked;
        }
        return ranked == null ? gathered : gathered + "\n" + ranked;
    }

    private static String peopleNotes(ExpertFinder.Result people, Map<String, Evidence> byId) {
        if (people == null) {
            return null;
        }
        if (people.experts().isEmpty()) {
            return "TeamBrain found no one with evidence for this in the sources you were given. Don't name anyone.";
        }
        var out = new StringBuilder("People TeamBrain ranked for this question from the sources above (strongest "
                + "evidence first). Describe them only as the sources show, cite the sources, not this list:\n");
        int i = 0;
        for (var x : people.experts()) {
            var ids = new ArrayList<String>();
            x.reasons().forEach(r -> byId.forEach((id, e) -> {
                if (e.documentId().equals(r.documentId()) && !ids.contains(id)) {
                    ids.add(id);
                }
            }));
            out.append(++i).append(". ").append(x.name());
            if (x.title() != null || x.team() != null) {
                out.append(" (").append(String.join(", ", Stream.of(x.title(), x.team()).filter(Objects::nonNull)
                        .toList())).append(')');
            }
            out.append(": ").append(x.strength().label()).append(" evidence. ")
                    .append(String.join("; ", x.reasons().stream().map(ExpertFinder.Reason::text).toList()));
            if (!ids.isEmpty()) {
                out.append(" [sources ").append(String.join(", ", ids)).append(']');
            }
            out.append('\n');
        }
        if (people.insufficient()) {
            out.append("None of them has strong or good evidence: say the evidence is limited rather than calling anyone an expert.\n");
        }
        return out.toString();
    }

    private void acquireGeneration() {
        try {
            if (!generations.tryAcquire(GENERATION_WAIT.toMillis(), TimeUnit.MILLISECONDS)) {
                meters.counter("teambrain.answers.busy").increment();
                throw new Busy();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Busy();
        }
    }

    private static void number(List<Evidence> evidence, List<Source> sources, Map<String, Evidence> byId) {
        sources.clear();
        byId.clear();
        for (int i = 0; i < evidence.size(); i++) {
            var e = evidence.get(i);
            String id = "S" + (i + 1);
            byId.put(id, e);
            sources.add(new Source(id, e.title(), e.section(), e.updatedAt() == null ? null : DAY.format(e.updatedAt()),
                    e.text()));
        }
    }

    static String clip(String text, int max) {
        if (text == null || text.length() <= max) {
            return text;
        }
        return text.substring(0, max - 1) + "…";
    }

    private List<Evidence> budget(List<Evidence> evidence) {
        var out = new ArrayList<Evidence>();
        int used = 0;
        for (var e : evidence) {
            if (used + e.text().length() > props.contextChars() && !out.isEmpty()) {
                break;
            }
            out.add(e);
            used += e.text().length();
        }
        return out;
    }

    // citations are renumbered 1..n in order of first use, so [S4][S1] becomes [1][2] for the reader
    private static String renumber(String text, List<String> cited, LinkedHashMap<String, Evidence> byId,
            List<Citation> out) {
        String result = text;
        int n = 0;
        for (String id : cited) {
            n++;
            var e = byId.get(id);
            String snippet = e.text().length() > 300 ? e.text().substring(0, 297) + "..." : e.text();
            out.add(new Citation(n, e.documentId(), e.passage(), e.title(), e.url(), e.source(), e.section(), snippet,
                    e.docType(), e.updatedAt()));
            result = result.replace("[" + id + "]", "[#" + n + "]");
        }
        return result.replace("[#", "[");
    }
}
