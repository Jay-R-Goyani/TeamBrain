package com.teambrain.agents.internal;

import com.teambrain.agents.ActionExecutor;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * SIMULATED executors: they produce the record a real execution would, labelled {@code mode: simulated},
 * and send nothing anywhere. The Jira one runs while {@code teambrain.agents.action-mode} is
 * {@code simulated} (the default); with {@code live}, the admin module's live executor creates the issue
 * through the workspace's Jira connection instead. A Slack draft is only ever saved, never posted.
 */
@Configuration(proxyBeanMethods = false)
class SimulatedExecutors {

    static final String MODE = "simulated";
    static final String NOTE = "SIMULATED: nothing was sent to the target system. TeamBrain recorded what would have been "
            + "created so the approval flow can be demonstrated end to end.";

    private final Map<UUID, AtomicInteger> issueNumbers = new ConcurrentHashMap<>();

    @Bean
    @ConditionalOnProperty(name = "teambrain.agents.action-mode", havingValue = "simulated", matchIfMissing = true)
    ActionExecutor simulatedJira() {
        return new ActionExecutor() {
            @Override
            public String type() {
                return Payloads.JIRA.type();
            }

            @Override
            public String mode() {
                return MODE;
            }

            @Override
            public Outcome execute(UUID tenantId, UUID actionId, Map<String, Object> payload) {
                int n = issueNumbers.computeIfAbsent(tenantId, k -> new AtomicInteger()).incrementAndGet();
                Object key = payload.get("projectKey");
                var result = new LinkedHashMap<String, Object>();
                result.put("mode", MODE);
                result.put("issueKey", (key == null ? "SIM" : key) + "-" + n);
                result.put("summary", payload.get("summary"));
                result.put("issueType", payload.get("issueType"));
                result.put("priority", payload.get("priority"));
                result.put("note", NOTE);
                return new Outcome(result, MODE);
            }
        };
    }

    @Bean
    ActionExecutor simulatedSlackDraft() {
        return new ActionExecutor() {
            @Override
            public String type() {
                return Payloads.SLACK.type();
            }

            @Override
            public String mode() {
                return MODE;
            }

            @Override
            public Outcome execute(UUID tenantId, UUID actionId, Map<String, Object> payload) {
                var result = new LinkedHashMap<String, Object>();
                result.put("mode", MODE);
                result.put("channel", payload.get("channel"));
                result.put("characters", payload.get("text") == null ? 0 : payload.get("text").toString().length());
                result.put("note", "SIMULATED: the draft was saved with this action; nothing was posted to Slack.");
                return new Outcome(result, MODE);
            }
        };
    }
}
