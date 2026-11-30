package com.teambrain.answers;

import java.util.List;
import java.util.function.Consumer;

/**
 * Something that writes the answer. LLM providers render {@link Grounding} into a prompt;
 * the extractive provider works on the evidence directly. Whatever comes back is validated by
 * the caller (citations, insufficient-evidence marker) before anyone sees it.
 */
public interface ChatProvider {

    /** One numbered piece of evidence: S1, S2, ... */
    record Source(String id, String title, String section, String updated, String text) {
    }

    record Grounding(String systemPrompt, String userPrompt, String question, List<Source> sources) {
    }

    /** Tokens a call used: as the provider reported them, or estimated (about four characters a token). */
    record Usage(int promptTokens, int completionTokens, boolean estimated) {

        public static Usage estimate(Grounding g, String completion) {
            int prompt = (g.systemPrompt().length() + g.userPrompt().length() + 3) / 4;
            return new Usage(prompt, ((completion == null ? 0 : completion.length()) + 3) / 4, true);
        }
    }

    record Completion(String text, Usage usage) {
    }

    String model();

    String generate(Grounding grounding);

    /** Streams the answer in pieces; the default calls {@link #generate} and sends it whole. */
    default String stream(Grounding grounding, Consumer<String> delta) {
        String text = generate(grounding);
        delta.accept(text);
        return text;
    }

    /** {@link #stream} plus what it cost; providers that report token counts override this. */
    default Completion complete(Grounding grounding, Consumer<String> delta) {
        String text = stream(grounding, delta);
        return new Completion(text, Usage.estimate(grounding, text));
    }
}
