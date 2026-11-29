package com.teambrain.search.internal;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Light, predictable query handling; no model involved, so search works when AI is down.
 * Normalizes whitespace and length and expands configured synonyms for the keyword retriever only
 * ("pto" also finds "leave"); the semantic retriever gets the user's words unchanged.
 *
 * <p>Keyword matching is "any of the words", ranked by how many match and how close together
 * they are (ts_rank_cd): a question like "how many days of leave do we get" must not require
 * every word to appear. Queries using search syntax (quotes, -exclusions) keep strict semantics.
 */
public final class QueryUnderstanding {

    public static final int MAX_LENGTH = 500;
    private static final Pattern SPACES = Pattern.compile("\\s+");
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}][\\p{L}\\p{N}'-]*");

    private final Map<String, List<String>> synonyms;

    public QueryUnderstanding(Map<String, List<String>> synonyms) {
        var lower = new HashMap<String, List<String>>();
        synonyms.forEach((k, v) -> lower.put(k.toLowerCase(Locale.ROOT), v));
        this.synonyms = Map.copyOf(lower);
    }

    /** {@code recent}: the question asks for the latest ("latest updates", "this week"); newer documents rank higher. */
    public record Query(String text, String keywordQuery, List<String> terms, boolean recent) {
    }

    // what the asker wants done, not what it's about: searching for these finds pages that happen to say "summary"
    private static final Set<String> INSTRUCTIONS = Set.of("summarize", "summarise", "summary", "tell", "explain",
            "describe", "list", "show", "give", "please", "latest", "recent", "recently", "newest", "current", "currently");
    private static final Pattern RECENT = Pattern.compile(
            "(?i)\\b(latest|recent(ly)?|newest|current(ly)?|today|yesterday|this (week|month)|last (week|few days))\\b");

    public Query understand(String raw) {
        String text = raw == null ? "" : SPACES.matcher(raw).replaceAll(" ").strip();
        if (text.length() > MAX_LENGTH) {
            text = text.substring(0, MAX_LENGTH);
        }
        var terms = new ArrayList<String>();
        var m = WORD.matcher(text.toLowerCase(Locale.ROOT));
        while (m.find()) {
            terms.add(m.group());
        }
        var expansions = new LinkedHashSet<String>();
        for (String t : terms) {
            for (String alt : synonyms.getOrDefault(t, List.of())) {
                expansions.add(alt.contains(" ") ? "\"" + alt + "\"" : alt);
            }
        }
        boolean syntax = text.contains("\"") || text.matches(".*(^|\\s)-\\S.*");
        var topical = terms.stream().filter(t -> !INSTRUCTIONS.contains(t)).toList();
        var any = new LinkedHashSet<String>(syntax ? List.of(text) : topical.isEmpty() ? terms : topical);
        any.addAll(expansions);
        // websearch syntax: "a or b or c"
        String keyword = String.join(" or ", any);
        return new Query(text, keyword, List.copyOf(terms), RECENT.matcher(text).find());
    }

    /**
     * Also searches the corrected spelling of each misspelled word, by keyword only. The question's own
     * wording still goes to semantic search: a word that isn't in any document is often a paraphrase
     * ("notebook" for laptop), which meaning-based search handles and a "correction" would break.
     */
    public Query withSpellings(Query q, Map<String, String> corrections) {
        if (corrections.isEmpty()) {
            return q;
        }
        var terms = new ArrayList<>(q.terms());
        terms.addAll(corrections.values());
        return new Query(q.text(), q.keywordQuery() + " or " + String.join(" or ", corrections.values()),
                List.copyOf(terms), q.recent());
    }
}
