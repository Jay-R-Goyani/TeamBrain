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
 *   <li>A sentence that states something no provided passage supports is removed, cited or not: a
 *       sentence that cited sources none of which hold it, and an uncited sentence that no passage
 *       clearly supports (one that does gets its citation). Kept uncited: statements that the sources
 *       don't say something, questions back to the user, and short lead-ins ("Here is what I found:").
 *       Figures in any kept sentence must appear in the evidence.</li>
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
    // figures in a sentence ("5%", "$210k", "09:31", "1.8"), and number words a passage might use instead
    private static final Pattern NUMBER = Pattern.compile("\\d+(?:[.,]\\d+)*");
    private static final Pattern LIST_NUMBER = Pattern.compile("^\\s*\\d+[.)]\\s");
    private static final List<String> NUMBER_WORDS = List.of("zero", "one", "two", "three", "four", "five", "six", "seven",
            "eight", "nine", "ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen",
            "nineteen", "twenty");
    // "Overall, ..." closing summaries: restate what was said, cite nothing
    private static final Pattern WRAP_UP = Pattern.compile("(?i)^\\s*(overall|in summary|in conclusion|to summari[sz]e|in short)\\b");
    // "...elsewhere. [S1]" and a line of nothing but markers: citations for the text before them
    private static final Pattern AFTER_STOP = Pattern.compile("([.!?])((?:[ \\t]*\\[S\\d{1,3}(?:\\s*,\\s*S\\d{1,3})*])+)");
    private static final Pattern MARKERS_ONLY = Pattern.compile("^\\s*(\\[S\\d{1,3}(?:\\s*,\\s*S\\d{1,3})*]\\s*)+$");
    private static final Pattern END = Pattern.compile("\\s*([.!?:;]*)\\s*$");
    // "The sources don't mention a release date", "I couldn't find...", "...is not specified": these
    // say what the evidence lacks, which is exactly what an answer should be allowed to say uncited
    private static final Pattern ABSENCE = Pattern.compile("(?i)(\\b(sources?|documents?|context|information provided)\\b"
            + ".{0,40}\\b(don't|do not|doesn't|does not|didn't|did not|no|not|never|only)\\b)"
            + "|(\\b(i|we)\\s+(couldn't|could not|can't|cannot|didn't|did not|was unable|were unable|found no)\\b)"
            + "|(\\b(isn't|is not|aren't|are not|wasn't|was not|weren't|were not|not)\\s+(clearly\\s+)?(mentioned|specified|stated"
            + "|documented|given|listed|available|provided|known|covered|recorded)\\b)"
            + "|(\\bno (information|mention|details?|record|date|evidence)\\b)");
    // a line that only introduces what follows: "Here is what I found:", "## Owners", "**Next steps**"
    private static final Pattern LEAD_IN = Pattern.compile("(:\\s*$)|(^\\s*#)|(^\\s*\\*\\*[^*]+\\*\\*:?\\s*$)");
    // content words above which an uncited sentence is a claim that needs a source
    static final int CLAIM_TERMS = 3;

    // a cited passage must contain this share of the sentence's content words (or at least SHARED of them)
    static final double SUPPORTED = 0.25;
    static final int SHARED = 3;
    // ...and a passage the model didn't cite must contain this much to take the citation over
    static final double REASSIGN = 0.5;

    private CitationValidator() {
    }

    public record Validated(String text, boolean insufficient, List<String> citedIds, int droppedMarkers,
            int correctedCitations, int droppedFigures, int droppedClaims) {
    }

    /** {@code sources}: each provided source id ("S1") and the text the model was shown for it. */
    public static Validated validate(String raw, Map<String, String> sources) {
        String text = THINK.matcher(raw == null ? "" : raw).replaceAll("").strip();
        text = withoutRepeats(attachStrayMarkers(BARE_NUMBER.matcher(text).replaceAll("")));
        if (text.isEmpty() || text.toUpperCase(Locale.ROOT).contains(PromptBuilder.INSUFFICIENT)) {
            return new Validated("", true, List.of(), 0, 0, 0, 0);
        }
        var sourceTerms = new LinkedHashMap<String, Set<String>>();
        var sourceNumbers = new LinkedHashMap<String, Set<String>>();
        sources.forEach((id, body) -> {
            sourceTerms.put(id, ExtractiveProvider.terms(body));
            sourceNumbers.put(id, numbers(body, true));
        });
        var allIds = List.copyOf(sources.keySet());
        int droppedFigures = 0;
        int droppedClaims = 0;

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
                String bare = MARKER.matcher(sentence).replaceAll("").replaceAll(" +([.!?])", "$1");
                var claim = ExtractiveProvider.terms(bare);
                if (given.isEmpty()) {
                    if (WRAP_UP.matcher(bare).find() && !bare.isBlank()) {
                        // an uncited "Overall, ..." restates what was said (rule 6 asks for none)
                        continue;
                    }
                    if (bare.isBlank() || bare.contains(InjectionGuard.IGNORED_NOTE) || ABSENCE.matcher(bare).find() || bare.strip().endsWith("?")
                            || LEAD_IN.matcher(bare).find() || claim.size() < CLAIM_TERMS) {
                        // nothing asserted that needs a source; a figure still has to come from the evidence
                        if (!figuresBacked(bare, allIds, sourceNumbers)) {
                            droppedFigures++;
                            continue;
                        }
                        sentences.add(bare);
                        continue;
                    }
                    var support = best(claim, sourceTerms);
                    if (support.isEmpty()) {
                        // a claim no passage holds: the model's own words, not the company's sources
                        droppedClaims++;
                        continue;
                    }
                    given = new ArrayList<>(List.of(support.get()));
                    corrected++;
                }

                var kept = given.stream().distinct().filter(id -> supports(claim, sourceTerms.get(id))).toList();
                if (kept.isEmpty()) {
                    kept = best(claim, sourceTerms).map(List::of).orElse(List.of());
                }
                if (kept.isEmpty()) {
                    // it cited sources, and none of them (or any other) says it
                    droppedClaims++;
                    corrected++;
                    continue;
                }
                if (!kept.equals(given.stream().distinct().toList())) {
                    corrected++;
                }
                if (!figuresBacked(sentence, kept, sourceNumbers)) {
                    // a number the cited passages don't contain ("50%" where the source says 5%) is worse
                    // than no sentence: the citation would vouch for it
                    droppedFigures++;
                    continue;
                }
                cited.addAll(kept);
                sentences.add(withMarkers(sentence, kept));
            }
            lines.add(String.join(" ", sentences));
        }
        if (cited.isEmpty()) {
            // an uncited answer isn't grounded in anything we can show: don't present it as an answer
            return new Validated("", true, List.of(), dropped, corrected, droppedFigures, droppedClaims);
        }
        dropWrapUp(lines);
        // a citation taken out mid-sentence leaves "Service , and"
        String tidy = String.join("\n", lines).replaceAll("[ \t]+([,.;:!?])", "$1").replaceAll("[ \t]{2,}", " ")
                .replaceAll("\n{3,}", "\n\n").strip();
        return new Validated(tidy, false, List.copyOf(cited), dropped, corrected, droppedFigures, droppedClaims);
    }

    /** Whether a sentence may be shown without a citation (it asserts nothing a source must back). */
    public static boolean mayStandUncited(String sentence) {
        String bare = MARKER.matcher(sentence).replaceAll("").strip();
        return bare.isEmpty() || bare.contains(InjectionGuard.IGNORED_NOTE) || ABSENCE.matcher(bare).find()
                || bare.endsWith("?") || LEAD_IN.matcher(bare).find()
                || ExtractiveProvider.terms(bare).size() < CLAIM_TERMS;
    }

    // markers after a sentence's full stop move before it; a line of only markers joins the line above
    static String attachStrayMarkers(String text) {
        var lines = new ArrayList<String>();
        for (String line : AFTER_STOP.matcher(text).replaceAll("$2$1").split("\n", -1)) {
            int last = lines.size() - 1;
            while (last >= 0 && lines.get(last).isBlank()) {
                last--;
            }
            if (MARKERS_ONLY.matcher(line).matches() && last >= 0) {
                var end = END.matcher(lines.get(last));
                end.find();
                String prev = lines.get(last);
                lines.set(last, prev.substring(0, end.start()) + " " + line.strip() + end.group(1));
                while (lines.size() > last + 1) {
                    lines.removeLast();
                }
            } else {
                lines.add(line);
            }
        }
        return String.join("\n", lines);
    }

    // the final sentence, when it's an uncited "Overall, ..." summary
    private static void dropWrapUp(List<String> lines) {
        for (int i = lines.size() - 1; i >= 0; i--) {
            if (lines.get(i).isBlank()) {
                continue;
            }
            var sentences = new ArrayList<>(List.of(SENTENCE_BREAK.split(lines.get(i))));
            String last = sentences.getLast();
            if (WRAP_UP.matcher(last).find() && !MARKER.matcher(last).find()) {
                sentences.removeLast();
                if (sentences.isEmpty()) {
                    lines.remove(i);
                } else {
                    lines.set(i, String.join(" ", sentences));
                }
            }
            return;
        }
    }

    private static boolean figuresBacked(String sentence, List<String> ids, Map<String, Set<String>> sourceNumbers) {
        var have = new HashSet<String>();
        ids.forEach(id -> have.addAll(sourceNumbers.getOrDefault(id, Set.of())));
        String claim = LIST_NUMBER.matcher(MARKER.matcher(sentence).replaceAll("")).replaceFirst("");
        return have.containsAll(numbers(claim, false));
    }

    // numbers as values ("09" = "9", "2,000" = "2000"); calendar years are left out, since a source dated
    // "nov 24" is often restated as "November 24, 2026". Passages also count their number words.
    static Set<String> numbers(String text, boolean withWords) {
        var out = new HashSet<String>();
        var m = NUMBER.matcher(text);
        while (m.find()) {
            String n = m.group().replace(",", "");
            if (n.matches("(19|20)\\d\\d")) {
                continue;
            }
            out.add(n.contains(".") ? n.replaceAll("\\.?0+$", "") : n.replaceFirst("^0+(?=\\d)", ""));
        }
        if (withWords) {
            String lower = text.toLowerCase(Locale.ROOT);
            for (int i = 0; i < NUMBER_WORDS.size(); i++) {
                if (Pattern.compile("\\b" + NUMBER_WORDS.get(i) + "\\b").matcher(lower).find()) {
                    out.add(String.valueOf(i));
                }
            }
        }
        return out;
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
