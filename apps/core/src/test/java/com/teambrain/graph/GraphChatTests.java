package com.teambrain.graph;

import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.IntegrationTest;
import com.teambrain.answers.AnswerProperties;
import com.teambrain.answers.AnswerService;
import com.teambrain.answers.ChatProvider.Grounding;
import com.teambrain.answers.ChatProvider;
import com.teambrain.answers.Citation;
import com.teambrain.answers.internal.ConversationRepository;
import com.teambrain.connectors.ConnectorTestSupport;
import com.teambrain.documents.Documents;
import com.teambrain.identity.IdentityImport;
import com.teambrain.indexing.IndexingService;
import com.teambrain.permissions.CurrentUsers.CurrentUser;
import com.teambrain.search.SearchService;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/** People questions in chat: answered from the experts' evidence, with the experts attached. */
@IntegrationTest
@Import(ConnectorTestSupport.class)
class GraphChatTests {

    @Autowired
    IdentityImport identity;
    @Autowired
    Documents documents;
    @Autowired
    IndexingService indexing;
    @Autowired
    GraphProcessing processing;
    @Autowired
    SearchService search;
    @Autowired
    ExpertFinder experts;
    @Autowired
    KnowledgeGraph graph;
    @Autowired
    ConversationRepository conversations;
    @Autowired
    AnswerProperties props;
    @Autowired
    MeterRegistry meters;
    @Autowired
    JdbcClient jdbc;

    GraphWorld w;
    AnswerService answers;
    final List<Grounding> prompts = new ArrayList<>();

    // a stand-in model that cites every source it's given, so the test sees what the graph put in front of it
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
                out.append("From ").append(source.title().replaceAll("[\\[\\]]", "")).append(" [").append(source.id())
                        .append("]. ");
            }
            return out.toString();
        }
    };

    @BeforeEach
    void setUp() {
        w = new GraphWorld(identity, documents, indexing, processing, jdbc);
        answers = new AnswerService(search, experts, graph, model, conversations, props, meters, Clock.systemUTC());
    }

    CurrentUser user(GraphWorld.Company c, String first) {
        var u = c.users.get(first);
        return new CurrentUser(c.ref(first), c.slug, u.email(), u.displayName());
    }

    @Test
    void aPeopleQuestionIsAnsweredFromTheExpertsEvidence() {
        var answer = answers.ask(user(w.a, "kamala"), "Who knows Kafka?", null, AnswerService.Listener.NONE);
        assertThat(answer.experts()).isNotEmpty();
        assertThat(answer.experts().getFirst().name()).isEqualTo("Shaurya Loke");
        var atlas = List.of(w.a.doc("atlas-arch"), w.a.doc("atlas-12"), w.a.doc("atlas-chat"), w.a.doc("payments"));
        assertThat(answer.citations()).extracting(Citation::documentId).containsAnyOf(atlas.toArray(UUID[]::new));
        // the model was told who was ranked and why, pointing at the sources
        assertThat(prompts.getLast().userPrompt()).contains("1. Shaurya Loke").contains("strong evidence");

        // a reopened conversation still shows them, until their evidence is revoked
        var kamala = user(w.a, "kamala");
        var stored = answers.conversation(kamala, answer.conversationId()).orElseThrow().messages().getLast();
        assertThat(stored.experts()).extracting(ExpertFinder.Expert::name).contains("Shaurya Loke");
        w.a.share("atlas-arch", "hr");
        var hidden = answers.conversation(kamala, answer.conversationId()).orElseThrow().messages().getLast();
        assertThat(hidden.content()).isEqualTo(AnswerService.HIDDEN);
        assertThat(hidden.experts()).isEmpty();
    }

    @Test
    void theOtherCompanyGetsNoOneFromThisOne() {
        var answer = answers.ask(user(w.b, "bea"), "Who knows Kafka?", null, AnswerService.Listener.NONE);
        assertThat(answer.experts()).isEmpty();
        assertThat(answer.citations()).extracting(Citation::documentId).doesNotContain(w.a.doc("atlas-arch"),
                w.a.doc("atlas-12"));
        // nothing of B's mentions Kafka, and nothing of A's is visible: the model isn't even asked
        assertThat(answer.status()).isEqualTo(AnswerService.Status.INSUFFICIENT_EVIDENCE);
        assertThat(prompts).isEmpty();
    }

    @Test
    void aQuestionAboutAProjectGetsWhatTheGraphKnows() {
        var answer = answers.ask(user(w.a, "kamala"), "What technologies does Project Atlas use?", null,
                AnswerService.Listener.NONE);
        assertThat(answer.experts()).isEmpty();
        assertThat(answer.status()).isEqualTo(AnswerService.Status.ANSWERED);
        assertThat(answer.citations()).extracting(Citation::documentId).containsAnyOf(w.a.doc("atlas-arch"),
                w.a.doc("atlas-12"));
    }

    @Test
    void peopleQuestionsAreRecognized() {
        assertThat(AnswerService.asksForPeople("Who knows Kafka?")).isTrue();
        assertThat(AnswerService.asksForPeople("Who can help me debug Kafka consumer lag?")).isTrue();
        assertThat(AnswerService.asksForPeople("Who is our Kubernetes expert?")).isTrue();
        assertThat(AnswerService.asksForPeople("Who worked on Project Atlas?")).isTrue();
        assertThat(AnswerService.asksForPeople("Who is receiving the highest salary?")).isFalse();
        assertThat(AnswerService.asksForPeople("What technologies does Project Atlas use?")).isFalse();
    }
}
