package com.teambrain.answers.internal;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Checks a generated answer against the sources it was given.
 *
 * <ul>
 *   <li>Citation markers that don't match a provided source are removed: a model can't invent a source.</li>
 *   <li>A citation must be backed by its passage: a cited passage that shares too few words with the
 *       sentence citing it is dropped, and if none of a sentence's citations hold, the citation moves
 *       to a provided passage that clearly supports the sentence. Models cite the wrong source far
 *       more often than they invent facts, and this cheap word-overlap check fixes much of it (in
 *       Amazon's CiteFix study it beat asking an LLM to match citations, at a fraction of the cost).</li>
 *   <li>If no valid citation remains, or the model said the evidence is insufficient, the answer
 *       becomes an insufficient-evidence reply.</li>
 * </ul>
 */
public final class CitationValidator {

    private static final Pattern MARKER = Pattern.compile("\\[(S\\d{1,3})(?:\\s*,\\s*(S\\d{1,3}))*]");
    private static final Pattern ID = Pattern.compile("S\\d{1,3}");
    private static final Pattern THINK = Pattern.compile("(?s)<think>.*?</think>");
    // "[3]" or "[#3]" written by the model would look like a citation in the UI without being one
    private static final Pattern BARE_NUMBER = Pattern.compile("\\[#?\\d{1,3}]");
    private static final Pattern SENTENCE_BREAK = Pattern.compile("(?<=[.!?])\\s+");
    private static final Pattern END = Pattern.compile("\\s*([.!?:;]*)\\s*$");

    // a cited passage must contain this share of the sentence's content words (or at least SHARED of them)
    static final double SUPPORTED = 0.25;
    static final int SHARED = 3;
    // ...and a passage the model didn't cite must contain this much to take the citation over
    static final double REASSIGN = 0.5;

    private CitationValidator() {
    }

    public record Validated(String text, boolean insufficient, List<String> citedIds, int droppedMarkers,
            int correctedCitations) {
    }

    /** {@code sources}: each provided source id ("S1") and the text the model was shown for it. */
    public static Validated validate(String raw, Map<String, String> sources) {
        String text = THINK.matcher(raw == null ? "" : raw).replaceAll("").strip();
        text = withoutRepeats(BARE_NUMBER.matcher(text).replaceAll(""));
        if (text.isEmpty() || text.toUpperCase(Locale.ROOT).contains(PromptBuilder.INSUFFICIENT)) {
            return new Validated("", true, List.of(), 0, 0);
        }
        var sourceTerms = new LinkedHashMap<String, Set<String>>();
        sources.forEach((id, body) -> sourceTerms.put(id, ExtractiveProvider.terms(body)));

        var cited = new LinkedHashSet<String>();
        int dropped = 0;
        int corrected = 0;
        var lines = new ArrayList<String>();
        for (String line : text.split("\n", -1)) {
            var sentences = new ArrayList<String>();
            for (String sentence : SENTENCE_BREAK.split(line)) {
                var given = new ArrayList<String>();
                Matcher m = ID.matcher(String.join(" ", markers(sentence)));
                while (m.find()) {
                    if (sources.containsKey(m.group())) {
                        given.add(m.group());
                    } else {
                        dropped++;
                    }
                }
                if (given.isEmpty()) {
                    sentences.add(MARKER.matcher(sentence).replaceAll("").replaceAll(" +([.!?])", "$1"));
                    continue;
                }
                var claim = ExtractiveProvider.terms(MARKER.matcher(sentence).replaceAll(""));
                var kept = given.stream().distinct().filter(id -> supports(claim, sourceTerms.get(id))).toList();
                if (kept.isEmpty()) {
                    kept = best(claim, sourceTerms).map(List::of).orElse(List.of());
                }
                if (!kept.equals(given.stream().distinct().toList())) {
                    corrected++;
                }
                cited.addAll(kept);
                sentences.add(withMarkers(sentence, kept));
            }
            lines.add(String.join(" ", sentences));
        }
        if (cited.isEmpty()) {
            // an uncited answer isn't grounded in anything we can show: don't present it as an answer
            return new Validated("", true, List.of(), dropped, corrected);
        }
        return new Validated(String.join("\n", lines).strip(), false, List.copyOf(cited), dropped, corrected);
    }

    private static List<String> markers(String sentence) {
        var out = new ArrayList<String>();
        Matcher m = MARKER.matcher(sentence);
        while (m.find()) {
            out.add(m.group());
        }
        return out;
    }

    private static boolean supports(Set<String> claim, Set<String> passage) {
        if (claim.size() < 2) {
            return true;  // too little to judge by words ("Yes [S1].")
        }
        long shared = claim.stream().filter(passage::contains).count();
        return shared >= SHARED || (double) shared / claim.size() >= SUPPORTED;
    }

    private static Optional<String> best(Set<String> claim, Map<String, Set<String>> sources) {
        if (claim.isEmpty()) {
            return Optional.empty();
        }
        String bestId = null;
        double bestShare = 0;
        for (var e : sources.entrySet()) {
            double share = (double) claim.stream().filter(e.getValue()::contains).count() / claim.size();
            if (share > bestShare) {
                bestShare = share;
                bestId = e.getKey();
            }
        }
        return bestShare >= REASSIGN ? Optional.of(bestId) : Optional.empty();
    }

    // the sentence without its markers, then the kept ones before its closing punctuation
    private static String withMarkers(String sentence, List<String> ids) {
        String bare = MARKER.matcher(sentence).replaceAll("").replaceAll(" +([.!?:;])", "$1").stripTrailing();
        if (ids.isEmpty()) {
            return bare;
        }
        var end = END.matcher(bare);
        end.find();
        String marks = ids.stream().map(id -> "[" + id + "]").collect(Collectors.joining());
        return bare.substring(0, end.start()) + " " + marks + end.group(1);
    }

    // Local models sometimes loop and write the same sentences again; keep the first of each
    // (compared without citation markers, case or spacing). Line breaks (lists) are kept.
    static String withoutRepeats(String text) {
        var seen = new HashSet<String>();
        var lines = new ArrayList<String>();
        for (String line : text.split("\n", -1)) {
            var kept = new ArrayList<String>();
            for (String sentence : SENTENCE_BREAK.split(line)) {
                String key = MARKER.matcher(sentence).replaceAll("").toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", " ")
                        .strip();
                if (key.length() < 12 || seen.add(key)) {
                    kept.add(sentence);
                }
            }
            if (!kept.isEmpty() || line.isBlank()) {
                lines.add(String.join(" ", kept));
            }
        }
        return String.join("\n", lines).strip();
    }
}
