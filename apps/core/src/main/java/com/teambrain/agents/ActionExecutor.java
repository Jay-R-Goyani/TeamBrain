package com.teambrain.agents;

import java.util.Map;

/**
 * Runs one approved action against its target system. Called only by {@code ActionService} after
 * it has claimed the row (approved → executing), never from a tool or an agent. One executor per
 * action type: simulated ones in this module, the live Jira one (action-mode live) in {@code admin},
 * which may use the connectors.
 */
public interface ActionExecutor {

    record Outcome(Map<String, Object> result, String mode) {
    }

    /** The target refused; the message is safe to show the approver ("no Jira project chosen", ...). */
    class Refused extends RuntimeException {
        public Refused(String message) {
            super(message);
        }
    }

    String type();

    /** {@code simulated}: nothing leaves TeamBrain, and every result says so; {@code live}: it does. */
    String mode();

    Outcome execute(java.util.UUID tenantId, java.util.UUID actionId, Map<String, Object> payload);
}
