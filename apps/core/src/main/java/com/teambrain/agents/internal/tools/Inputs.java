package com.teambrain.agents.internal.tools;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.UUID;

/** The tools' input records: small, typed and validated before any tool runs. */
public final class Inputs {

    private Inputs() {
    }

    public record Query(@NotBlank @Size(max = 500) String query, @Min(1) @Max(10) int limit) {
        public Query(String query) {
            this(query, 8);
        }
    }

    public record EntityQuery(@NotBlank @Size(max = 200) String query,
            @Pattern(regexp = "PERSON|TEAM|PROJECT|SERVICE|TECHNOLOGY|TOPIC|DECISION|INCIDENT") String type,
            @Min(1) @Max(25) int limit) {
    }

    public record EntityId(@NotNull UUID entityId) {
    }

    public record DocumentId(@NotNull UUID documentId, @Min(0) @Max(10000) Integer passage) {
    }

    public record TwoDocuments(@NotNull UUID first, @NotNull UUID second) {
    }

    /**
     * An action to propose. The payload is built by the agent from validated evidence and the
     * answer it wrote; the person approving sees and may edit every field.
     */
    public record Proposal(@NotBlank @Pattern(regexp = "create_jira_issue|draft_slack_message") String type,
            @NotBlank @Size(max = 200) String title, @NotBlank @Size(max = 2000) String reason,
            @Size(max = 500) String impact, @NotNull java.util.Map<String, Object> payload,
            @NotNull java.util.List<Evidence> evidence, UUID conversationId, UUID messageId) {
    }

    public record Evidence(@NotNull UUID documentId, @Size(max = 300) String title) {
    }
}
