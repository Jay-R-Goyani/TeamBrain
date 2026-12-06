package com.teambrain.sensitive.internal;

import com.teambrain.audit.AuditLog;
import com.teambrain.documents.sensitive.FindingStore;
import com.teambrain.documents.sensitive.ScanSource;
import com.teambrain.platform.ApiPaths;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.time.Clock;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The sensitive-data worker's API (role and client {@code teambrain-worker}, enforced by the security
 * configuration). The worker is a system actor without a tenant of its own: it names the tenant from
 * the Kafka event, and a document of any other tenant is simply not found. Reading text is audited;
 * reports carry types, counts and passage numbers only, so there is nothing secret to log.
 */
@RestController
@RequestMapping(ApiPaths.V1 + "/internal/documents")
class WorkerApiController {

    // how long the worker should wait before asking again for a document that isn't indexed yet
    static final String RETRY_AFTER_SECONDS = "10";

    private final ScanSource source;
    private final FindingStore store;
    private final AuditLog audit;
    private final Clock clock;

    WorkerApiController(ScanSource source, FindingStore store, AuditLog audit, Clock clock) {
        this.source = source;
        this.store = store;
        this.audit = audit;
        this.clock = clock;
    }

    record Passage(int ordinal, String heading, String content) {
    }

    /** {@code sourceVersion}: the version the passages were cut from (at least the one asked for). */
    record DocumentText(UUID documentId, UUID tenantId, long sourceVersion, String title, List<Passage> passages) {
    }

    /**
     * The document's indexed text, if it has been indexed at {@code version} or later. 409 (with
     * Retry-After) while indexing hasn't caught up, 422 if indexing gave up on it, 404 if it doesn't
     * exist in that tenant or was deleted.
     */
    @GetMapping("/{documentId}/text")
    ResponseEntity<?> text(Authentication auth, @PathVariable UUID documentId, @RequestParam UUID tenantId,
            @RequestParam(defaultValue = "0") long version) {
        var text = source.text(tenantId, documentId, version);
        return switch (text.availability()) {
            case READY -> {
                audit.record(tenantId, actor(auth), "sensitive.text_read", "document", documentId.toString(),
                        Map.of("version", text.version(), "passages", text.passages().size()));
                yield ResponseEntity.ok(new DocumentText(documentId, tenantId, text.version(), text.title(),
                        text.passages().stream().map(p -> new Passage(p.ordinal(), p.heading(), p.content())).toList()));
            }
            case NOT_INDEXED_YET -> ResponseEntity.status(HttpStatus.CONFLICT)
                    .header(HttpHeaders.RETRY_AFTER, RETRY_AFTER_SECONDS)
                    .body(problem(HttpStatus.CONFLICT, "not indexed at this version yet"));
            case INDEXING_FAILED -> ResponseEntity.status(HttpStatus.UNPROCESSABLE_CONTENT)
                    .body(problem(HttpStatus.UNPROCESSABLE_CONTENT, "indexing failed: no text to scan"));
            case NOT_FOUND -> notFound();
        };
    }

    record ReportedFinding(
            @NotNull @Pattern(regexp = "[a-z][a-z0-9_]{0,63}") String type,
            @NotNull @Pattern(regexp = "secret|pii") String category,
            @NotNull @Pattern(regexp = "high|medium|low") String severity,
            @Min(1) @Max(1_000_000) int count,
            @NotNull @Size(max = 20) List<@NotNull @PositiveOrZero Integer> passages,
            boolean inTitle) {
    }

    /** {@code sourceVersion}: the version of the text that was scanned (from the text endpoint). */
    record Report(
            @NotNull UUID tenantId,
            @PositiveOrZero long sourceVersion,
            @NotNull @Pattern(regexp = "[A-Za-z0-9._/+-]{1,100}") String scanner,
            @NotNull @Size(max = 100) List<@NotNull @Valid ReportedFinding> findings) {
    }

    /**
     * Replaces the document's findings with this report (an empty list: scanned, nothing found).
     * Idempotent; a report older than the stored scan is acknowledged and ignored ({@code stale}).
     */
    @PutMapping("/{documentId}/sensitive-findings")
    ResponseEntity<?> report(@PathVariable UUID documentId, @Valid @RequestBody Report report) {
        var types = new HashSet<String>();
        if (!report.findings().stream().allMatch(f -> types.add(f.type()))) {
            return ResponseEntity.badRequest().body(problem(HttpStatus.BAD_REQUEST, "each finding type at most once"));
        }
        var findings = report.findings().stream()
                .map(f -> new FindingStore.Finding(f.type(), f.category(), f.severity(), f.count(),
                        f.passages().stream().distinct().sorted().toList(), f.inTitle()))
                .toList();
        var outcome = store.replace(report.tenantId(), documentId, report.sourceVersion(), report.scanner(), findings,
                clock.instant());
        return switch (outcome) {
            case STORED -> ResponseEntity.ok(Map.of("outcome", "stored"));
            case STALE -> ResponseEntity.ok(Map.of("outcome", "stale"));
            case UNKNOWN_VERSION -> ResponseEntity.status(HttpStatus.UNPROCESSABLE_CONTENT)
                    .body(problem(HttpStatus.UNPROCESSABLE_CONTENT, "the document has no such version"));
            case NOT_FOUND -> notFound();
        };
    }

    private static ResponseEntity<ProblemDetail> notFound() {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(problem(HttpStatus.NOT_FOUND, "document not found"));
    }

    private static ProblemDetail problem(HttpStatus status, String detail) {
        return ProblemDetail.forStatusAndDetail(status, detail);
    }

    // the client the token was issued to (the security configuration only lets worker clients in)
    private static String actor(Authentication auth) {
        String client = auth instanceof JwtAuthenticationToken jwt ? jwt.getToken().getClaimAsString("azp") : null;
        return "service:" + (client == null ? "unknown" : client);
    }
}
