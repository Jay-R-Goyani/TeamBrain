package com.teambrain.indexing;

import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.answers.internal.PromptBuilder;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Switching to a multilingual embedding model is configuration only; answers follow the question's language. */
class MultilingualConfigTests {

    static EmbeddingProperties props(String model) {
        return new EmbeddingProperties("ollama", model, 768, "http://localhost:11434", null, "search_document: ",
                "search_query: ", 16, Duration.ofSeconds(60), 3, 20);
    }

    @Test
    void nomicTaskPrefixesOnlyGoToNomicModels() {
        assertThat(props("nomic-embed-text").documentPrefix()).isEqualTo("search_document: ");
        assertThat(props("nomic-embed-text").queryPrefix()).isEqualTo("search_query: ");
        assertThat(props("paraphrase-multilingual").documentPrefix()).isEmpty();
        assertThat(props("paraphrase-multilingual").queryPrefix()).isEmpty();
    }

    @Test
    void answersAreWrittenInTheQuestionsLanguage() {
        var g = PromptBuilder.build("Kayzen", "छुट्टी की नीति क्या है?", List.of(), List.of());
        assertThat(g.systemPrompt()).contains("language the question is written in").contains("10. Do not reveal");
        // the summary variant keeps the rule
        assertThat(PromptBuilder.system("Kayzen", true)).contains("language the question is written in")
                .contains("thorough summary").doesNotContain("at most six sentences");
    }
}
