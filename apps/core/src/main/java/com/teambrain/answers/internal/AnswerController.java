package com.teambrain.answers.internal;

import com.teambrain.answers.AnswerProperties;
import com.teambrain.answers.AnswerService.Answer;
import com.teambrain.answers.AnswerService;
import com.teambrain.answers.Citation;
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
import jakarta.validation.constraints.Pattern;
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
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@Tag(name = "Answers", description = "Grounded answers with citations, conversations and feedback")
class AnswerController {

    private final AnswerService answers;
    private final CurrentUsers currentUsers;
    private final RateLimiter limiter;
    private final AnswerProperties props;
    private final ExecutorService streams = Executors.newVirtualThreadPerTaskExecutor();

    @PreDestroy
    void close() {
        streams.shutdownNow();
    }

    private final Traces traces;

    AnswerController(AnswerService answers, CurrentUsers currentUsers, RateLimiter limiter, AnswerProperties props,
            Traces traces) {
        this.traces = traces;
        this.answers = answers;
        this.currentUsers = currentUsers;
        this.limiter = limiter;
        this.props = props;
    }

    record Ask(@NotBlank @Size(max = 2000) String question, UUID conversationId) {
    }

    @Operation(summary = "Ask a question; the answer cites only sources the caller may read")
    @PostMapping(ApiPaths.V1 + "/answers")
    Answer ask(Authentication auth, @Valid @RequestBody Ask body) {
        return answers.ask(user(auth, true), body.question(), body.conversationId(), AnswerService.Listener.NONE);
    }

    @Operation(summary = "Ask with streaming (Server-Sent Events): stage, delta ..., then answer (validated) or error")
    @PostMapping(value = ApiPaths.V1 + "/answers/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    SseEmitter stream(Authentication auth, @Valid @RequestBody Ask body) {
        var user = user(auth, true);
        var emitter = new SseEmitter(props.timeout().toMillis() + 30_000);
        // the worker continues the request's trace
        Future<?> work = streams.submit(traces.wrap(() -> {
            try {
                var answer = answers.ask(user, body.question(), body.conversationId(), new AnswerService.Listener() {
                    @Override
                    public void stage(String stage) {
                        send(emitter, "stage", Map.of("stage", stage));
                    }

                    @Override
                    public void delta(String text) {
                        send(emitter, "delta", Map.of("text", text));
                    }
                });
                // the validated answer replaces whatever was streamed (invalid citations removed)
                send(emitter, "answer", answer);
                emitter.complete();
            } catch (AnswerService.NotFound e) {
                send(emitter, "error", Map.of("status", 404, "detail", e.getMessage()));
                emitter.complete();
            } catch (AnswerService.InvalidQuestion e) {
                send(emitter, "error", Map.of("status", 400, "detail", e.getMessage()));
                emitter.complete();
            } catch (AnswerService.Busy e) {
                send(emitter, "error", Map.of("status", 429, "detail", e.getMessage()));
                emitter.complete();
            } catch (RuntimeException e) {
                send(emitter, "error", Map.of("status", 500, "detail", "the answer could not be generated"));
                emitter.complete();
            }
        }));
        // the browser went away: stop generating (the interrupt reaches the model call)
        emitter.onTimeout(() -> work.cancel(true));
        emitter.onError(e -> work.cancel(true));
        return emitter;
    }

    @Operation(summary = "The caller's conversations, newest first")
    @GetMapping(ApiPaths.V1 + "/conversations")
    List<ConversationRepository.Conversation> conversations(Authentication auth,
            @RequestParam(defaultValue = "30") int limit) {
        return answers.conversations(user(auth, false), limit);
    }

    @Operation(summary = "One conversation; answers whose sources are no longer readable are hidden")
    @GetMapping(ApiPaths.V1 + "/conversations/{id}")
    AnswerService.ConversationView conversation(Authentication auth, @PathVariable UUID id) {
        return answers.conversation(user(auth, false), id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "conversation not found"));
    }

    record Rename(@NotBlank @Size(max = 120) String title) {
    }

    @Operation(summary = "Rename one of the caller's conversations")
    @PatchMapping(ApiPaths.V1 + "/conversations/{id}")
    ConversationRepository.Conversation rename(Authentication auth, @PathVariable UUID id,
            @Valid @RequestBody Rename body) {
        return answers.rename(user(auth, false), id, body.title())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "conversation not found"));
    }

    @Operation(summary = "Delete one of the caller's conversations")
    @DeleteMapping(ApiPaths.V1 + "/conversations/{id}")
    ResponseEntity<Void> delete(Authentication auth, @PathVariable UUID id) {
        if (!answers.delete(user(auth, false), id)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "conversation not found");
        }
        return ResponseEntity.noContent().build();
    }

    @Operation(summary = "A citation of one of the caller's answers (404 if its source is no longer readable)")
    @GetMapping(ApiPaths.V1 + "/answers/{messageId}/citations/{n}")
    Citation citation(Authentication auth, @PathVariable UUID messageId, @PathVariable int n) {
        return answers.citation(user(auth, false), messageId, n)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "citation not found"));
    }

    record AnswerFeedback(@NotBlank @Pattern(regexp = "helpful|not_helpful") String rating,
            @Pattern(regexp = "incorrect|incomplete|wrong_sources|not_relevant|outdated|other") String reason,
            @Size(max = 500) String comment) {
    }

    @Operation(summary = "Rate an answer (one rating per user and answer; later ones replace it)")
    @PostMapping(ApiPaths.V1 + "/answers/{messageId}/feedback")
    ResponseEntity<Map<String, String>> feedback(Authentication auth, @PathVariable UUID messageId,
            @Valid @RequestBody AnswerFeedback body) {
        answers.feedback(user(auth, false), messageId, body.rating(), body.reason(),
                body.comment() == null || body.comment().isBlank() ? null : body.comment().strip());
        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of("status", "recorded"));
    }

    @ExceptionHandler(AnswerService.NotFound.class)
    ProblemDetail notFound(AnswerService.NotFound e) {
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

    private CurrentUser user(Authentication auth, boolean asking) {
        var user = currentUsers.resolve(auth).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.FORBIDDEN, "no TeamBrain user for this token"));
        if (asking && !limiter.allow("answers:" + user.ref().userId(), props.requestsPerMinute())) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "too many questions, try again in a minute");
        }
        return user;
    }

    private static void send(SseEmitter emitter, String name, Object data) {
        try {
            emitter.send(SseEmitter.event().name(name).data(data, MediaType.APPLICATION_JSON));
        } catch (IOException | IllegalStateException e) {
            // client went away; the answer is still stored in the conversation
        }
    }
}
