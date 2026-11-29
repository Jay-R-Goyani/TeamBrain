package com.teambrain.search;

import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.search.internal.QueryUnderstanding;
import java.util.Map;
import org.junit.jupiter.api.Test;

class QueryUnderstandingTests {

    final QueryUnderstanding understanding = new QueryUnderstanding(Map.of());

    @Test
    void whatTheAskerWantsDoneIsntSearchedFor() {
        var q = understanding.understand("Summarize the latest team updates");
        assertThat(q.keywordQuery()).isEqualTo("the or team or updates").doesNotContain("summarize").doesNotContain("latest");
        assertThat(q.recent()).isTrue();
        // a question made only of such words still searches for them
        assertThat(understanding.understand("summary").keywordQuery()).isEqualTo("summary");
    }

    @Test
    void recencyIsAnIntentNotAKeyword() {
        assertThat(understanding.understand("what changed this week in payments").recent()).isTrue();
        assertThat(understanding.understand("recent incidents").recent()).isTrue();
        assertThat(understanding.understand("what is the leave policy").recent()).isFalse();
    }
}
