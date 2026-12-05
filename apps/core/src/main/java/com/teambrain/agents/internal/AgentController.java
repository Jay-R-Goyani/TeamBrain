package com.teambrain.agents.internal;

import com.teambrain.agents.ActionService;
import com.teambrain.agents.ActionService.ActionView;
import com.teambrain.agents.AgentProperties;
import com.teambrain.agents.AgentService;
import com.teambrain.agents.AgentService.Result;
import com.teambrain.agents.AgentService.TaskView;
import com.teambrain.agents.AgentService.ToolInfo;
import com.teambrain.answers.AnswerService;
import com.teambrain.permissions.CurrentUsers.CurrentUser;
import com.teambrain.permissions.CurrentUsers;
import com.teambrain.platform.ApiPaths;
import com.teambrain.shared.RateLimiter;
import com.teambrain.shared.Traces;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.PreDestroy;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping(ApiPaths.V1 + "/agent")
@Tag(name = "Agent", description = "Bounded, tool-using runs that gather evidence as the caller and may propose actions; "
        + "actions wait for the caller's explicit approval of the exact payload")
class AgentController {

    private final AgentService agent;
    private final ActionService actions;
    private final CurrentUsers currentUsers;
    private final RateLimiter limiter;
    private final AgentProperties props;
    private final long streamTimeoutMs;
    private final ExecutorService streams = Executors.newVirtualThreadPerTaskExecutor();

    AgentController(AgentService agent, ActionService actions, CurrentUsers currentUsers, RateLimiter limiter, AgentProperties props,
            com.teambrain.answers.AnswerProperties answers, Traces traces) {
        this.traces = traces;
        this.agent = agent;
        this.actions = actions;
        this.currentUsers = currentUsers;
        this.limiter = limiter;
        this.props = props;
        this.streamTimeoutMs = props.taskTimeout().toMillis() + answers.timeout().toMillis() + 30_000;
    }

    private final Traces traces;

    @PreDestroy
    void close() {
        streams.shutdownNow();
    }

    record Request(@NotBlank @Size(max = 2000) String request, UUID conversationId) {
    }

    @Operation(summary = "Run the agent and wait for its result")
    @PostMapping("/tasks")
    Result run(Authentication auth, @Valid @RequestBody Request body) {
        return agent.run(user(auth, true), body.request(), body.conversationId(), AgentService.Listener.NONE);
    }

    @Operation(summary = "Run the agent with Server-Sent Events: task, activity..., stage, delta..., then answer or error")
    @PostMapping(value = "/tasks/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    SseEmitter stream(Authentication auth, @Valid @RequestBody Request body) {
        var user = user(auth, true);
        var emitter = new SseEmitter(streamTimeoutMs);
        // the worker continues the request's trace
        Future<?> work = streams.submit(traces.wrap(() -> {
            try {
                var result = agent.run(user, body.request(), body.conversationId(), new AgentService.Listener() {
                    @Override
                    public void task(UUID taskId) {
                        send(emitter, "task", Map.of("taskId", taskId));
                    }

                    @Override
                    public void activity(AgentService.Activity activity) {
                        send(emitter, "activity", activity);
                    }

                    @Override
                    public void stage(String stage) {
                        send(emitter, "stage", Map.of("stage", stage));
                    }

                    @Override
                    public void delta(String text) {
                        send(emitter, "delta", Map.of("text", text));
                    }
                });
                send(emitter, "answer", result);
            } catch (AgentService.Cancelled e) {
                send(emitter, "cancelled", Map.of("detail", e.getMessage()));
            } catch (AnswerService.NotFound e) {
                send(emitter, "error", Map.of("status", 404, "detail", e.getMessage()));
            } catch (AnswerService.InvalidQuestion e) {
                send(emitter, "error", Map.of("status", 400, "detail", e.getMessage()));
            } catch (AgentService.TooBusy | AnswerService.Busy e) {
                send(emitter, "error", Map.of("status", 429, "detail", e.getMessage()));
            } catch (RuntimeException e) {
                send(emitter, "error", Map.of("status", 500, "detail", "the agent run could not be completed"));
            } finally {
                emitter.complete();
            }
        }));
        // the browser went away: the interrupt stops the tools and the model call
        emitter.onTimeout(() -> work.cancel(true));
        emitter.onError(e -> work.cancel(true));
        return emitter;
    }

    @Operation(summary = "One of the caller's runs: status, activities, steps and proposals")
    @GetMapping("/tasks/{id}")
    TaskView task(Authentication auth, @PathVariable UUID id) {
        return agent.task(user(auth, false), id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "task not found"));
    }

    @Operation(summary = "Stop one of the caller's running tasks")
    @PostMapping("/tasks/{id}/cancel")
    ResponseEntity<Map<String, String>> cancel(Authentication auth, @PathVariable UUID id) {
        if (!agent.cancel(user(auth, false), id)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no running task with this id");
        }
        return ResponseEntity.accepted().body(Map.of("status", "cancelling"));
    }

    @Operation(summary = "The tools the agent may use, with their risk class and limits")
    @GetMapping("/tools")
    List<ToolInfo> tools(Authentication auth) {
        user(auth, false);
        return agent.tools();
    }

    // ---- actions ------------------------------------------------------------------------------

    @Operation(summary = "The caller's proposed actions in a conversation, or those still awaiting their decision")
    @GetMapping("/actions")
    List<ActionView> actions(Authentication auth, @RequestParam(required = false) UUID conversationId,
            @RequestParam(defaultValue = "20") int limit) {
        var user = user(auth, false);
        return conversationId == null ? actions.pending(user, limit) : actions.inConversation(user, conversationId);
    }

    @Operation(summary = "One action (404 unless it is the caller's, or the caller administers the workspace)")
    @GetMapping("/actions/{id}")
    ActionView action(Authentication auth, @PathVariable UUID id) {
        return actions.find(user(auth, false), CurrentUsers.isWorkspaceAdmin(auth), id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "action not found"));
    }

    record Payload(@NotNull Map<String, Object> payload) {
    }

    @Operation(summary = "Change the payload of a proposal still awaiting approval; it then needs a fresh approval")
    @PutMapping("/actions/{id}/payload")
    ActionView edit(Authentication auth, @PathVariable UUID id, @Valid @RequestBody Payload body) {
        return actions.edit(user(auth, false), CurrentUsers.isWorkspaceAdmin(auth), id, body.payload());
    }

    record Approval(@NotBlank @Size(max = 64) String payloadHash) {
    }

    @Operation(summary = "Approve exactly the payload with this hash and execute the action (409 if it changed or was decided)")
    @PostMapping("/actions/{id}/approve")
    ActionView approve(Authentication auth, @PathVariable UUID id, @Valid @RequestBody Approval body) {
        var user = user(auth, false);
        if (!limiter.allow("actions:" + user.ref().userId(), props.requestsPerMinute())) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "too many approvals, try again in a minute");
        }
        return actions.approve(user, CurrentUsers.isWorkspaceAdmin(auth), id, body.payloadHash());
    }

    record Rejection(@Size(max = 500) String reason) {
    }

    @Operation(summary = "Reject a proposal")
    @PostMapping("/actions/{id}/reject")
    ActionView reject(Authentication auth, @PathVariable UUID id, @RequestBody(required = false) @Valid Rejection body) {
        return actions.reject(user(auth, false), CurrentUsers.isWorkspaceAdmin(auth), id, body == null ? null : body.reason());
    }

    @Operation(summary = "Withdraw a proposal")
    @PostMapping("/actions/{id}/cancel")
    ActionView cancelAction(Authentication auth, @PathVariable UUID id) {
        return actions.cancel(user(auth, false), CurrentUsers.isWorkspaceAdmin(auth), id);
    }

    // ---- errors ------------------------------------------------------------------------------

    @ExceptionHandler(ActionService.NotFound.class)
    ProblemDetail notFound(ActionService.NotFound e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.getMessage());
    }

    @ExceptionHandler(ActionService.NotAllowed.class)
    ProblemDetail notAllowed(ActionService.NotAllowed e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.FORBIDDEN, e.getMessage());
    }

    @ExceptionHandler(ActionService.Conflict.class)
    ProblemDetail conflict(ActionService.Conflict e) {
        var problem = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, e.getMessage());
        problem.setProperty("action", e.current());
        return problem;
    }

    @ExceptionHandler(Payloads.InvalidPayload.class)
    ProblemDetail invalidPayload(Payloads.InvalidPayload e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.getMessage());
    }

    @ExceptionHandler(AnswerService.NotFound.class)
    ProblemDetail conversationNotFound(AnswerService.NotFound e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.getMessage());
    }

    @ExceptionHandler(AnswerService.Busy.class)
    ProblemDetail busy(AnswerService.Busy e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.TOO_MANY_REQUESTS, e.getMessage());
    }

    @ExceptionHandler(AnswerService.InvalidQuestion.class)
    ProblemDetail invalid(AnswerService.InvalidQuestion e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.getMessage());
    }

    @ExceptionHandler(AgentService.TooBusy.class)
    ProblemDetail busy(AgentService.TooBusy e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.TOO_MANY_REQUESTS, e.getMessage());
    }

    @ExceptionHandler(AgentService.Cancelled.class)
    ProblemDetail cancelled(AgentService.Cancelled e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, e.getMessage());
    }

    private CurrentUser user(Authentication auth, boolean starting) {
        var user = currentUsers.resolve(auth).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.FORBIDDEN, "no TeamBrain user for this token"));
        if (starting && !limiter.allow("agent:" + user.ref().userId(), props.requestsPerMinute())) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "too many requests, try again in a minute");
        }
        return user;
    }

    private static void send(SseEmitter emitter, String name, Object data) {
        try {
            emitter.send(SseEmitter.event().name(name).data(data, MediaType.APPLICATION_JSON));
        } catch (IOException | IllegalStateException e) {
            // client went away; the task and its answer are still stored
        }
    }
}
