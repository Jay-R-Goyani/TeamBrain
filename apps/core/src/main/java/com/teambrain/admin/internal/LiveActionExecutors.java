package com.teambrain.admin.internal;

import com.teambrain.agents.ActionExecutor;
import com.teambrain.connectors.ConnectorService;
import com.teambrain.connectors.spi.IssueWriter;
import com.teambrain.shared.Traces;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * LIVE execution ({@code teambrain.agents.action-mode=live}): an approved "create Jira issue" proposal is
 * created in Jira through the workspace's own Jira connection, as that connection's account. Here because
 * this module may use both the agents (whose executor this is) and the connectors (which hold the
 * credentials); neither of those may depend on the other.
 *
 * <p>Each issue carries a label made from the action's id: the connector returns an issue that already
 * has it instead of creating another, so a retry after a timeout can't create a duplicate.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "teambrain.agents.action-mode", havingValue = "live")
class LiveActionExecutors {

    static final String MODE = "live";

    static String marker(UUID actionId) {
        return "teambrain-" + actionId.toString().replace("-", "").substring(0, 16);
    }

    @Bean
    ActionExecutor liveJira(ConnectorService connectors, MeterRegistry meters, Traces traces) {
        return new ActionExecutor() {
            @Override
            public String type() {
                return "create_jira_issue";
            }

            @Override
            public String mode() {
                return MODE;
            }

            @Override
            public Outcome execute(UUID tenantId, UUID actionId, Map<String, Object> payload) {
                IssueWriter.CreatedIssue created;
                try (var step = traces.step("jira create issue").tag("action.mode", MODE)
                        .tag("jira.project", (String) payload.get("projectKey"))) {
                    try {
                        created = connectors.createIssue(tenantId, "jira", new IssueWriter.NewIssue(
                                (String) payload.get("projectKey"), (String) payload.get("issueType"),
                                (String) payload.get("summary"), (String) payload.get("description"),
                                (String) payload.get("priority"), marker(actionId)));
                    } catch (ConnectorService.WriteRefused e) {
                        step.fail("refused");
                        meters.counter("teambrain.actions.live", "type", type(), "outcome", "refused").increment();
                        throw new ActionExecutor.Refused(e.getMessage());
                    } catch (RuntimeException e) {
                        step.fail(e);
                        meters.counter("teambrain.actions.live", "type", type(), "outcome", "failed").increment();
                        throw e;
                    }
                    String outcome = created.alreadyExisted() ? "existing" : "created";
                    step.tag("jira.issue", created.key()).tag("action.outcome", outcome);
                    meters.counter("teambrain.actions.live", "type", type(), "outcome", outcome).increment();
                }
                var result = new LinkedHashMap<String, Object>();
                result.put("mode", MODE);
                result.put("issueKey", created.key());
                result.put("url", created.url());
                if (created.alreadyExisted()) {
                    result.put("note", "This issue already existed for this approval; no second one was created.");
                }
                return new Outcome(result, MODE);
            }
        };
    }
}
