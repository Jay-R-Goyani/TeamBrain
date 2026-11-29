package com.teambrain.search.internal;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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

    public record Query(String text, String keywordQuery, List<String> terms) {
    }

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
        var any = new LinkedHashSet<String>(syntax ? List.of(text) : terms);
        any.addAll(expansions);
        // websearch syntax: "a or b or c"
        String keyword = String.join(" or ", any);
        return new Query(text, keyword, List.copyOf(terms));
    }
}
