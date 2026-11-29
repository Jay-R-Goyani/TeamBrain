package com.teambrain.answers.internal;

import com.teambrain.answers.ChatProvider;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * NO LANGUAGE MODEL. Answers by quoting the retrieved sentences that best match the question,
 * each with its citation. Deterministic, so tests and the evaluation baseline are repeatable;
 * also the fallback when no model is configured. It can't paraphrase, combine facts or notice
 * contradictions, and it says "insufficient evidence" when no sentence covers enough of the
 * question.
 */
public class ExtractiveProvider implements ChatProvider {

    private static final Pattern SENTENCE = Pattern.compile("(?<=[.!?])\\s+|\\n+");
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]+");
    static final Set<String> STOP = Set.of("the", "a", "an", "of", "to", "and", "or", "in", "on", "for", "is", "are",
            "was", "were", "be", "it", "this", "that", "with", "as", "at", "by", "from", "what", "which", "who", "how",
            "do", "does", "did", "can", "i", "we", "our", "my", "you", "your", "there", "any", "much", "many", "when",
            "where", "why", "about", "tell", "me", "please", "per", "get", "have", "has", "us");

    @Override
    public String model() {
        return "extractive-v1 (no LLM)";
    }

    @Override
    public String generate(Grounding g) {
        Set<String> wanted = terms(g.question());
        if (wanted.isEmpty()) {
            return PromptBuilder.INSUFFICIENT;
        }
        record Scored(String sentence, String source, double score, int order) {
        }
        var scored = new ArrayList<Scored>();
        int order = 0;
        for (Source s : g.sources()) {
            for (String sentence : SENTENCE.split(s.text())) {
                String clean = sentence.replaceAll("^[#>*\\-\\s]+", "").strip();
                if (clean.length() < 15 || clean.length() > 400 || InjectionGuard.suspicious(clean)) {
                    continue;
                }
                var own = terms(clean);
                var have = new HashSet<>(own);
                have.addAll(terms(s.title()));
                long ownHits = wanted.stream().filter(own::contains).count();
                long hits = wanted.stream().filter(have::contains).count();
                double coverage = (double) hits / wanted.size();
                // the title can help, but the sentence itself has to be about the question
                if (ownHits >= Math.max(1, Math.round(wanted.size() / 3.0)) && hits >= Math.min(2, wanted.size())
                        && coverage >= 0.5) {
                    scored.add(new Scored(clean, s.id(), coverage, order++));
                }
            }
        }
        if (scored.isEmpty()) {
            return PromptBuilder.INSUFFICIENT;
        }
        scored.sort(Comparator.comparingDouble(Scored::score).reversed().thenComparingInt(Scored::order));
        var out = new ArrayList<String>();
        var used = new HashSet<String>();
        for (var s : scored) {
            if (out.size() == 3) {
                break;
            }
            if (used.add(s.sentence())) {
                String sentence = s.sentence().endsWith(".") || s.sentence().endsWith("?") || s.sentence().endsWith("!")
                        ? s.sentence() : s.sentence() + ".";
                out.add(sentence + " [" + s.source() + "]");
            }
        }
        return String.join(" ", out);
    }

    static Set<String> terms(String text) {
        var out = new HashSet<String>();
        if (text == null) {
            return out;
        }
        var m = WORD.matcher(text.toLowerCase(Locale.ROOT));
        while (m.find()) {
            String w = m.group();
            if (!STOP.contains(w) && w.length() > 1) {
                out.add(w.length() > 3 && w.endsWith("s") && !w.endsWith("ss") ? w.substring(0, w.length() - 1) : w);
            }
        }
        return out;
    }

    /** Share of a sentence's content words found in the text: a cheap support check for evaluation. */
    public static double support(String sentence, String evidence) {
        var claim = terms(sentence.replaceAll("\\[S\\d+]", ""));
        if (claim.isEmpty()) {
            return 1;
        }
        var have = terms(evidence);
        return (double) claim.stream().filter(have::contains).count() / claim.size();
    }
}
