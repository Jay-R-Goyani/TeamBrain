package com.teambrain.agents.internal.tools;

import com.teambrain.agents.ActionService;
import com.teambrain.agents.ActionService.ActionView;
import com.teambrain.agents.internal.ActionRepository.EvidenceRef;
import com.teambrain.agents.internal.Tool;
import com.teambrain.agents.internal.tools.Inputs.Proposal;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Records an action proposal for the requesting user to approve. The only tool with PROPOSE risk,
 * and still nothing runs: the proposal waits in {@code awaiting_approval} until a person approves
 * that exact payload. Called by the agent only when the user's own request asked for the action.
 */
@Component
public class ProposeAction implements Tool<Proposal, ActionView> {

    private final ActionService actions;

    ProposeAction(ActionService actions) {
        this.actions = actions;
    }

    @Override
    public String name() {
        return "ProposeAction";
    }

    @Override
    public String description() {
        return "Propose a Jira issue or a Slack draft for the requester to review and approve. Nothing is executed.";
    }

    @Override
    public Class<Proposal> inputType() {
        return Proposal.class;
    }

    @Override
    public Risk risk() {
        return Risk.PROPOSE;
    }

    @Override
    public String activity(Proposal input) {
        return "Preparing a proposal for your approval";
    }

    @Override
    public ActionView run(Context context, Proposal input) {
        return actions.propose(context.user(), context.taskId(), input.conversationId(), input.messageId(), input.type(),
                input.title(), input.reason(), input.impact(), input.payload(),
                input.evidence().stream().map(e -> new EvidenceRef(e.documentId(), e.title())).toList());
    }

    @Override
    public Map<String, Object> summarize(ActionView output) {
        return Map.of("actionId", output.id().toString(), "type", output.type(), "status", output.status());
    }
}
