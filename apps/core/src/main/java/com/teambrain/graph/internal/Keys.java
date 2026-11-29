package com.teambrain.graph.internal;

import java.util.Locale;

/** Normalized names: how two spellings of one entity end up with the same key. */
final class Keys {

    private Keys() {
    }

    /** "Spring Boot", "spring-boot" and "SPRING BOOT" all give "spring boot". */
    static String of(String name) {
        return name == null ? "" : name.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}.+#]+", " ").strip();
    }

    /** Projects with and without the word: "Project Atlas", "Atlas" and "#project-atlas" are one project. */
    static String project(String name) {
        String key = of(name == null ? null : name.strip().replaceFirst("^#", ""));
        return key.startsWith("project ") ? key.substring("project ".length()) : key;
    }
}
