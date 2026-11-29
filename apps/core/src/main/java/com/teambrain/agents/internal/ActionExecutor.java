package com.teambrain.agents.internal;

import java.util.Map;

/**
 * Runs one approved action against its target system. Called only by {@code ActionService} after
 * it has claimed the row (approved → executing), never from a tool or an agent.
 */
public interface ActionExecutor {

    record Outcome(Map<String, Object> result, String mode) {
    }

    String type();

    /** {@code simulated}: nothing leaves TeamBrain, and every result says so. */
    String mode();

    Outcome execute(java.util.UUID tenantId, java.util.UUID actionId, Map<String, Object> payload);
}
