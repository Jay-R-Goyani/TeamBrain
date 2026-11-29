package com.teambrain.graph;

import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;

/**
 * How a document supports a relationship, strongest first. The difference matters: being named
 * as an owner or assigned the work is direct evidence, being mentioned is not evidence of work.
 */
public enum EvidenceKind {
    DIRECTORY, OWNER, ASSIGNED, AUTHORED, DECIDED, REPORTED, PARTICIPATED, DESCRIBED, MENTIONED;

    @JsonValue
    public String code() {
        return name().toLowerCase(Locale.ROOT);
    }

    public static EvidenceKind of(String code) {
        return valueOf(code.toUpperCase(Locale.ROOT));
    }
}
