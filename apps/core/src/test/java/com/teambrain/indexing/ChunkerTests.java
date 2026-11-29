package com.teambrain.indexing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.teambrain.indexing.internal.Chunker.Chunk;
import com.teambrain.indexing.internal.Chunker;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ChunkerTests {

    final Chunker chunker = new Chunker(300, 500, 60, 80);

    static String sentences(String topic, int n) {
        var sb = new StringBuilder();
        for (int i = 1; i <= n; i++) {
            sb.append("Sentence ").append(i).append(" about ").append(topic).append(" explains one detail clearly. ");
        }
        return sb.toString().strip();
    }

    @Test
    void shortDocumentIsOneChunk() {
        var chunks = chunker.chunk("Office hours are 9 to 5.");
        assertThat(chunks).singleElement().satisfies(c -> {
            assertThat(c.content()).isEqualTo("Office hours are 9 to 5.");
            assertThat(c.heading()).isNull();
            assertThat(c.ordinal()).isZero();
        });
        assertThat(chunker.chunk("   ")).isEmpty();
        assertThat(chunker.chunk(null)).isEmpty();
    }

    @Test
    void headingsBecomeAHeadingPathAndSplitSections() {
        String text = "# Travel\n\n" + sentences("booking", 4) + "\n\n## Allowances\n\n" + sentences("allowance", 4)
                + "\n\n# Leave\n\n" + sentences("leave", 4);
        var chunks = chunker.chunk(text);
        assertThat(chunks).extracting(Chunk::heading).containsSubsequence("Travel", "Travel > Allowances", "Leave");
        assertThat(chunks).allSatisfy(c -> assertThat(c.content()).doesNotStartWith("#"));
        assertThat(chunks.stream().filter(c -> "Travel > Allowances".equals(c.heading())))
                .allSatisfy(c -> assertThat(c.content()).contains("allowance").doesNotContain("leave"));
    }

    @Test
    void longTextIsSplitAtSentencesWithinLimitsAndOverlaps() {
        var chunks = chunker.chunk(sentences("expenses", 40));
        assertThat(chunks).hasSizeGreaterThan(5);
        assertThat(chunks).allSatisfy(c -> {
            assertThat(c.content().length()).isLessThanOrEqualTo(500);
            assertThat(c.content()).endsWith(".");          // no sentence cut in half
        });
        // each chunk after the first repeats the end of the previous one
        for (int i = 1; i < chunks.size(); i++) {
            String previous = chunks.get(i - 1).content();
            String firstSentence = chunks.get(i).content().split("(?<=\\.) ")[0];
            assertThat(previous).contains(firstSentence);
        }
        // offsets point back into the original text
        assertThat(chunks.getFirst().start()).isZero();
        assertThat(chunks.getLast().end()).isEqualTo(sentences("expenses", 40).length());
    }

    @Test
    void wordsLongerThanTheLimitAreCutAndNothingIsLost() {
        String text = "x".repeat(1200);
        var chunks = chunker.chunk(text);
        assertThat(chunks).allSatisfy(c -> assertThat(c.content().length()).isLessThanOrEqualTo(500));
        assertThat(String.join("", chunks.stream().map(Chunk::content).toList()).replace(" ", "")).contains("x".repeat(500));
    }

    @Test
    void tinySectionsAreMergedInsteadOfFragmented() {
        String text = "# A\n\nOne line.\n\n# B\n\nTwo line.\n\n# C\n\nThree line.";
        var chunks = chunker.chunk(text);
        assertThat(chunks).singleElement().satisfies(c ->
                assertThat(c.content()).contains("One line.").contains("Two line.").contains("Three line."));
    }

    @Test
    void sameInputGivesTheSameChunksAndKeys() {
        String text = "# T\n\n" + sentences("determinism", 30);
        assertThat(chunker.chunk(text)).isEqualTo(chunker.chunk(text));
        UUID doc = UUID.randomUUID();
        String key = Chunker.key(doc, 0, "Intro", "abc");
        assertThat(key).isEqualTo(Chunker.key(doc, 0, "Intro", "abc")).hasSize(64)
                .isNotEqualTo(Chunker.key(doc, 1, "Intro", "abc"))
                .isNotEqualTo(Chunker.key(doc, 0, "Other", "abc"))
                .isNotEqualTo(Chunker.key(doc, 0, "Intro", "abd"))
                .isNotEqualTo(Chunker.key(UUID.randomUUID(), 0, "Intro", "abc"));
    }

    @Test
    void theContextHeaderNamesTheDocumentAndTheSection() {
        assertThat(Chunker.contextHeader("Leave Policy", "Parental leave")).isEqualTo("Leave Policy > Parental leave");
        // headings from a "# Title" line already carry the title
        assertThat(Chunker.contextHeader("Leave Policy", "Leave Policy > Parental leave")).isEqualTo("Leave Policy > Parental leave");
        assertThat(Chunker.contextHeader("Leave Policy", null)).isEqualTo("Leave Policy");
        assertThat(Chunker.contextHeader(null, null)).isEmpty();
    }

    @Test
    void hostileHeadingLinesAreProcessedInLinearTime() {
        // this shape took minutes with the old heading regex (catastrophic backtracking)
        String text = "# a" + " ".repeat(200_000) + "b\n" + "#".repeat(50_000) + "\n# " + "#".repeat(100_000);
        long start = System.nanoTime();
        var chunks = chunker.chunk(text);
        assertThat((System.nanoTime() - start) / 1_000_000).isLessThan(2_000);
        assertThat(chunks).isNotEmpty();
        assertThat(chunker.chunk("#NoSpace is not a heading\n\nbody")).singleElement()
                .satisfies(c -> assertThat(c.heading()).isNull());
        assertThat(chunker.chunk("## Closing hashes ##\n\nbody")).singleElement()
                .satisfies(c -> assertThat(c.heading()).isEqualTo("Closing hashes"));
    }

    @Test
    void rejectsNonsenseSizes() {
        assertThatThrownBy(() -> new Chunker(100, 50, 10, 10)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Chunker(100, 200, 100, 10)).isInstanceOf(IllegalArgumentException.class);
        assertThat(new Chunker(100, 200, 0, 0).chunk(List.of("a").getFirst())).hasSize(1);
    }
}
