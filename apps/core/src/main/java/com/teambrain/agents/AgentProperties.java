package com.teambrain.agents;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Agent limits and action settings ({@code teambrain.agents.*}). Every run is bounded by all of
 * them at once: number of tool calls, time per tool, time for the whole tool phase, and the number
 * of runs one person may have going.
 *
 * @param maxToolCalls         tool calls one run may make, whatever the plan says
 * @param toolTimeout          one tool call; a slower one fails and the run goes on without it
 * @param taskTimeout          the whole tool phase; the answer is then written from what was found
 * @param maxConcurrentTasks   runs one user may have in flight at once (more get 429)
 * @param requestsPerMinute    runs started per user per minute
 * @param actionExpiry         how long a proposed action waits for approval before it expires
 * @param actionMode           {@code simulated} (nothing leaves TeamBrain; results say so) or {@code live} (not available yet)
 * @param executionTimeout     one action execution
 * @param modelPlanner         when the rules don't recognise a request, let the model choose read-only tools
 *                             (it sees only the request, never documents); one extra model call per such request
 */
@ConfigurationProperties("teambrain.agents")
public record AgentProperties(int maxToolCalls, Duration toolTimeout, Duration taskTimeout, int maxConcurrentTasks,
        int requestsPerMinute, Duration actionExpiry, String actionMode, Duration executionTimeout,
        boolean modelPlanner) {
}
