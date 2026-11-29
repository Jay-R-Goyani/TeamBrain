package com.teambrain.graph.internal;

import com.teambrain.graph.EntityType;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Which graph entities a question names: technologies and topics from the vocabulary, projects and services by name. */
public final class Mentions {

    public record Named(EntityType type, String key, String name) {
    }

    private Mentions() {
    }

    /** {@code projects} and {@code services}: the tenant's known names by key, as {@link GraphRepository#names} gives them. */
    public static List<Named> in(String question, Map<String, String> projects, Map<String, String> services) {
        var out = new LinkedHashMap<String, Named>();
        for (var m : Vocabulary.find(question)) {
            String name = m.term().name();
            out.putIfAbsent(m.term().type() + ":" + Keys.of(name), new Named(m.term().type(), Keys.of(name), name));
        }
        String text = " " + Keys.of(question) + " ";
        projects.forEach((key, name) -> {
            // single short words ("app") would match too much; project names are distinctive
            if (key.length() >= 4 && text.contains(" " + key + " ")) {
                out.putIfAbsent("PROJECT:" + Keys.project(name), new Named(EntityType.PROJECT, Keys.project(name), name));
            }
        });
        services.forEach((key, name) -> {
            if (text.contains(" " + key + " ")) {
                out.putIfAbsent("SERVICE:" + Keys.of(name), new Named(EntityType.SERVICE, Keys.of(name), name));
            }
        });
        return List.copyOf(out.values());
    }

    /** "Which projects are similar to Atlas?" */
    public static boolean asksForRelated(String question) {
        String q = question.toLowerCase(Locale.ROOT);
        return List.of("similar", "related", "comparable", "connected to").stream().anyMatch(q::contains)
                || q.matches(".*\\bprojects? like\\b.*");
    }
}
