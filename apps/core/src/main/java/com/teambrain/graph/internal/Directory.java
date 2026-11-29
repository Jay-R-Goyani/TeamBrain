package com.teambrain.graph.internal;

import com.teambrain.identity.Users.DirectoryEntry;
import com.teambrain.identity.Users.Team;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One tenant's people and teams, and how a mention in text maps to one of them. A mention
 * resolves only when it identifies a single person: their email, their handle (the part of the
 * email before the @), or their full name when no one else has the same name. A first name alone,
 * or a name two people share, stays unresolved: guessing would attach work to the wrong person.
 */
final class Directory {

    private static final Pattern EMAIL = Pattern.compile("[\\w.+-]+@[\\w-]+(?:\\.[\\w-]+)+");
    private static final Pattern CAPITALIZED = Pattern.compile("\\b\\p{Lu}\\p{Ll}+\\b");
    private static final Pattern HANDLE = Pattern.compile("(?<![\\w@])@([a-z0-9][\\w.-]*[a-z0-9])", Pattern.CASE_INSENSITIVE);

    record Person(DirectoryEntry entry) {
        String key() {
            return entry.email().toLowerCase(Locale.ROOT);
        }
    }

    record Mention(Person person, int start, int end) {
    }

    private final Map<String, Person> byEmail = new HashMap<>();
    private final Map<String, Person> byHandle = new HashMap<>();
    private final Map<String, List<Person>> byName = new HashMap<>();
    private final Map<String, Integer> firstNames = new HashMap<>();
    private final Map<String, Team> teams = new HashMap<>();

    Directory(List<DirectoryEntry> entries) {
        for (var e : entries) {
            var p = new Person(e);
            String email = e.email().toLowerCase(Locale.ROOT);
            byEmail.put(email, p);
            byHandle.merge(email.substring(0, email.indexOf('@')), p, (a, b) -> null);
            byName.computeIfAbsent(norm(e.displayName()), k -> new ArrayList<>()).add(p);
            String first = e.displayName().strip().split("\\s+")[0];
            firstNames.merge(first, 1, Integer::sum);
            for (var t : e.teams()) {
                teams.put(norm(t.name()), t);
                teams.put(norm(t.key()), t);
            }
        }
    }

    /** A person named by an email, handle or unique full name (metadata fields, speaker lines). */
    Optional<Person> resolve(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        String s = raw.strip();
        if (s.startsWith("@")) {
            return Optional.ofNullable(byHandle.get(s.substring(1).toLowerCase(Locale.ROOT)));
        }
        if (s.contains("@")) {
            return Optional.ofNullable(byEmail.get(s.toLowerCase(Locale.ROOT)));
        }
        var named = byName.getOrDefault(norm(s), List.of());
        return named.size() == 1 ? Optional.of(named.getFirst()) : Optional.empty();
    }

    Optional<Team> team(String name) {
        return Optional.ofNullable(name == null ? null : teams.get(norm(name)));
    }

    /** People this text names unambiguously: emails, @handles and exact full names. */
    List<Mention> mentions(String text) {
        var out = new ArrayList<Mention>();
        if (text == null) {
            return out;
        }
        Matcher m = EMAIL.matcher(text);
        while (m.find()) {
            var p = byEmail.get(m.group().toLowerCase(Locale.ROOT));
            if (p != null) {
                out.add(new Mention(p, m.start(), m.end()));
            }
        }
        m = HANDLE.matcher(text);
        while (m.find()) {
            var p = byHandle.get(m.group(1).toLowerCase(Locale.ROOT));
            if (p != null) {
                out.add(new Mention(p, m.start(), m.end()));
            }
        }
        for (var e : byName.entrySet()) {
            if (e.getValue().size() != 1) {
                continue;
            }
            String name = e.getValue().getFirst().entry().displayName();
            int at = indexOfWord(text, name);
            if (at >= 0) {
                out.add(new Mention(e.getValue().getFirst(), at, at + name.length()));
            }
        }
        return out;
    }

    /**
     * First names (and names shared by several people) that appear in the text without being part
     * of a resolved mention: references the extractor deliberately doesn't attach to anyone.
     */
    int unresolved(String text, List<Mention> resolved) {
        if (text == null) {
            return 0;
        }
        var covered = new boolean[text.length()];
        resolved.forEach(r -> Arrays.fill(covered, r.start(), Math.min(r.end(), text.length()), true));
        Set<String> seen = new HashSet<>();
        // a full name several people share counts once (and its first name isn't counted again)
        for (var e : byName.entrySet()) {
            String name = e.getValue().getFirst().entry().displayName();
            int at = e.getValue().size() > 1 ? indexOfWord(text, name) : -1;
            if (at >= 0) {
                seen.add(e.getKey());
                Arrays.fill(covered, at, at + name.length(), true);
            }
        }
        Matcher m = CAPITALIZED.matcher(text);
        while (m.find()) {
            if (!covered[m.start()] && firstNames.containsKey(m.group())) {
                seen.add(m.group());
            }
        }
        return seen.size();
    }

    static String norm(String s) {
        return s == null ? "" : s.strip().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
    }

    // whole-word, case-sensitive: "Ana Rao" must not match inside "Ana Raoul"
    private static int indexOfWord(String text, String word) {
        int from = 0;
        while (true) {
            int at = text.indexOf(word, from);
            if (at < 0) {
                return -1;
            }
            int end = at + word.length();
            boolean startOk = at == 0 || !Character.isLetterOrDigit(text.charAt(at - 1));
            boolean endOk = end >= text.length() || !Character.isLetterOrDigit(text.charAt(end));
            if (startOk && endOk) {
                return at;
            }
            from = at + 1;
        }
    }
}
