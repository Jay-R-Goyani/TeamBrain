package com.teambrain.documents;

import java.time.Instant;
import java.util.List;

/** Optional restrictions on a search. Empty lists and nulls mean "any". */
public record SearchFilters(List<String> sources, List<String> docTypes, Instant updatedAfter, Instant updatedBefore,
        String author) {

    public SearchFilters {
        sources = sources == null ? List.of() : List.copyOf(sources);
        docTypes = docTypes == null ? List.of() : List.copyOf(docTypes);
        author = author == null || author.isBlank() ? null : author.strip();
    }

    public static SearchFilters none() {
        return new SearchFilters(List.of(), List.of(), null, null, null);
    }
}
