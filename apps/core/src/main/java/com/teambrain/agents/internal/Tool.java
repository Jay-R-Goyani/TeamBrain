package com.teambrain.agents.internal;

import com.teambrain.permissions.CurrentUsers.CurrentUser;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

/**
 * One thing an agent can do. Every tool runs as the requesting user through services that already
 * enforce permissions (search, graph, Expert Finder): a tool never widens what the user could see
 * by hand. Inputs are small records validated with Jakarta annotations before the tool runs; the
 * step log and the audit trail only ever see {@link #summarize} (counts and ids, no document text).
 *
 * @param <I> the validated input record
 * @param <O> the output the agent builds its answer from
 */
public interface Tool<I, O> {

    /** What running the tool could do. Agents only have READ and PROPOSE tools; nothing executes. */
    enum Risk {
        /** reads content the user may read anyway */
        READ,
        /** records a proposal that waits for a person's approval */
        PROPOSE
    }

    /** Who is asking and which run this is; the deadline bounds the whole tool phase. */
    record Context(CurrentUser user, UUID taskId, long deadlineNanos) {
        public boolean expired() {
            return System.nanoTime() > deadlineNanos;
        }
    }

    String name();

    String description();

    Class<I> inputType();

    Risk risk();

    /** Own timeout, or null for the configured default. */
    default Duration timeout() {
        return null;
    }

    /** The short line shown to the user while the tool runs ("Searching project documentation"). */
    String activity(I input);

    O run(Context context, I input);

    /** Counts and ids for the step log; never content. */
    Map<String, Object> summarize(O output);
}
