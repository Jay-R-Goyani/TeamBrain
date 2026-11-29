package com.teambrain.search.internal;

import com.teambrain.documents.DocumentSearch;
import com.teambrain.documents.SearchFilters;
import com.teambrain.permissions.CurrentUsers.CurrentUser;
import com.teambrain.permissions.CurrentUsers;
import com.teambrain.platform.ApiPaths;
import com.teambrain.search.SearchProperties;
import com.teambrain.search.SearchService.SearchRequest;
import com.teambrain.search.SearchService;
import com.teambrain.shared.RateLimiter;
import io.micrometer.core.instrument.MeterRegistry;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Employee-facing search endpoints. The caller is always taken from the token (tenant claim +
 * subject); nothing in a request can name another tenant or user.
 */
@RestController
@Tag(name = "Search", description = "Permission-aware hybrid search, suggestions, filters and document preview")
class SearchController {

    private final SearchService search;
    private final CurrentUsers currentUsers;
    private final RateLimiter limiter;
    private final SearchProperties props;
    private final SearchFeedbackRepository feedback;
    private final MeterRegistry meters;

    SearchController(SearchService search, CurrentUsers currentUsers, RateLimiter limiter, SearchProperties props,
            SearchFeedbackRepository feedback, MeterRegistry meters) {
        this.search = search;
        this.currentUsers = currentUsers;
        this.limiter = limiter;
        this.props = props;
        this.feedback = feedback;
        this.meters = meters;
    }

    @Operation(summary = "Search documents the caller may read")
    @GetMapping(ApiPaths.V1 + "/search")
    SearchService.Response search(Authentication auth, @RequestParam String q,
            @RequestParam(required = false) List<String> source, @RequestParam(required = false) List<String> type,
            @RequestParam(required = false) Instant updatedAfter, @RequestParam(required = false) Instant updatedBefore,
            @RequestParam(required = false) String author, @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int size, @RequestParam(required = false) Integer offset) {
        var user = user(auth, "search");
        if (q.isBlank() || q.length() > 500) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "q must be 1-500 characters");
        }
        if (page < 0 || page > 100 || size < 1 || size > props.maxPageSize()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "page must be 0-100 and size 1-" + props.maxPageSize());
        }
        if (offset != null && (offset < 0 || offset > 5000)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "offset must be 0-5000");
        }
        return search.search(user.ref(), new SearchRequest(q,
                new SearchFilters(source, type, updatedAfter, updatedBefore, author), page, size, offset));
    }

    record Suggestions(List<String> suggestions) {
    }

    @Operation(summary = "Title suggestions for typeahead (readable documents only)")
    @GetMapping(ApiPaths.V1 + "/search/suggest")
    Suggestions suggest(Authentication auth, @RequestParam String q) {
        var user = user(auth, "suggest");
        return new Suggestions(q.length() > 200 ? List.of() : search.suggest(user.ref(), q, 8));
    }

    @Operation(summary = "Filter values present in documents the caller may read")
    @GetMapping(ApiPaths.V1 + "/search/filters")
    DocumentSearch.Facets filters(Authentication auth) {
        return search.filters(user(auth, "search").ref());
    }

    @Operation(summary = "Preview a document: re-checks permissions on every call; 404 if not readable")
    @GetMapping(ApiPaths.V1 + "/documents/{id}")
    ResponseEntity<SearchService.Preview> preview(Authentication auth, @PathVariable UUID id,
            @RequestParam(required = false) Integer passage, @RequestParam(required = false) String q) {
        var user = user(auth, "search");
        return search.preview(user.ref(), id, passage, q == null || q.length() > 500 ? null : q)
                .map(ResponseEntity::ok)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "document not found"));
    }

    record SearchFeedback(@NotBlank @Size(max = 500) String query, UUID documentId,
            @NotBlank @Pattern(regexp = "helpful|not_helpful") String rating,
            @Pattern(regexp = "not_relevant|outdated|missing_result|other") String reason) {
    }

    @Operation(summary = "Rate a search result (the query is stored only as a hash)")
    @PostMapping(ApiPaths.V1 + "/search/feedback")
    ResponseEntity<Map<String, String>> feedback(Authentication auth, @Valid @RequestBody SearchFeedback body) {
        var user = user(auth, "feedback");
        if (body.documentId() != null && search.stillReadable(user.ref(), List.of(body.documentId())).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "document not found");
        }
        feedback.save(user.ref().tenantId(), user.ref().userId(), body.query(), body.documentId(), body.rating(),
                body.reason());
        meters.counter("teambrain.search.feedback", "rating", body.rating()).increment();
        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of("status", "recorded"));
    }

    private CurrentUser user(Authentication auth, String bucket) {
        var user = currentUsers.resolve(auth).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.FORBIDDEN, "no TeamBrain user for this token"));
        if (!limiter.allow(bucket + ":" + user.ref().userId(), props.requestsPerMinute())) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "too many requests, try again in a minute");
        }
        return user;
    }
}
