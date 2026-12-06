package com.teambrain.admin.internal;

import com.teambrain.connectors.ConnectorErrors;
import com.teambrain.connectors.ConnectorService;
import com.teambrain.connectors.ConnectorView;
import com.teambrain.connectors.CreateConnector;
import com.teambrain.connectors.UpdateConnector;
import com.teambrain.agents.AgentService;
import com.teambrain.answers.AiUsage;
import com.teambrain.audit.AuditLog;
import com.teambrain.documents.DocumentSearch;
import com.teambrain.graph.GraphProcessing;
import com.teambrain.identity.Tenant;
import com.teambrain.identity.Tenants;
import com.teambrain.identity.Users;
import com.teambrain.indexing.Embeddings;
import com.teambrain.indexing.IndexingService;
import com.teambrain.permissions.CurrentUsers.CurrentUser;
import com.teambrain.permissions.CurrentUsers;
import com.teambrain.platform.ApiPaths;
import com.teambrain.sensitive.SensitiveFindings;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * A company's own administration: its sources, indexing and people. Callers need the
 * teambrain-workspace-admin role and an active TeamBrain user; the workspace is always the one in
 * their token. Anything belonging to another workspace is reported as not found.
 */
@RestController
@RequestMapping(ApiPaths.V1 + "/workspace")
@Tag(name = "Workspace administration")
class WorkspaceController {

    private final CurrentUsers currentUsers;
    private final Tenants tenants;
    private final Users users;
    private final ConnectorService connectors;
    private final IndexingService indexing;
    private final Embeddings embeddings;
    private final JsonMapper json;
    private final Path sampleDataRoot;
    private final Path handbookRepo;
    private final String answerModel;
    private final GraphProcessing graph;
    private final DocumentSearch documents;
    private final AgentService agents;
    private final AiUsage usage;
    private final AuditLog audit;
    private final SensitiveFindings sensitive;

    WorkspaceController(CurrentUsers currentUsers, Tenants tenants, Users users, ConnectorService connectors,
            IndexingService indexing, Embeddings embeddings, JsonMapper json, GraphProcessing graph,
            DocumentSearch documents, AgentService agents, AuditLog audit, AiUsage usage, SensitiveFindings sensitive,
            // strings, not Path: in a web app Spring would resolve a relative Path against the servlet context
            @Value("${teambrain.kayzen.data-dir}") String kayzenDir, @Value("${teambrain.handbook.repo-path}") String handbookRepo,
            @Value("${teambrain.answers.provider}") String answerProvider,
            @Value("${teambrain.answers.model:}") String answerModel) {
        this.currentUsers = currentUsers;
        this.tenants = tenants;
        this.users = users;
        this.connectors = connectors;
        this.indexing = indexing;
        this.embeddings = embeddings;
        this.json = json;
        // generated datasets sit side by side (kayzen/generated/<name>), one per sample workspace
        this.sampleDataRoot = Path.of(kayzenDir).toAbsolutePath().normalize().getParent();
        this.handbookRepo = Path.of(handbookRepo).toAbsolutePath().normalize();
        this.answerModel = "extractive".equals(answerProvider) ? "extractive (no model)" : answerProvider + "/" + answerModel;
        this.graph = graph;
        this.documents = documents;
        this.agents = agents;
        this.usage = usage;
        this.audit = audit;
        this.sensitive = sensitive;
    }

    private record Admin(CurrentUser user, Tenant tenant) {
    }

    private Admin admin(Authentication auth) {
        var user = currentUsers.resolve(auth)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN, "no TeamBrain user for this token"));
        if (!CurrentUsers.isWorkspaceAdmin(auth)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "workspace administrators only");
        }
        var tenant = tenants.findBySlug(user.tenantSlug()).orElseThrow();
        return new Admin(user, tenant);
    }

    // --- overview --------------------------------------------------------------------------

    record WorkspaceInfo(String slug, String name, boolean demo) {
    }

    record UserCounts(long active, long disabled) {
    }

    record SourceCounts(int total, int healthy, int failing, int needsAttention) {
    }

    record DocumentCounts(long indexed, long pending, long failed) {
    }

    record Models(String embeddings, String answers) {
    }

    record Overview(WorkspaceInfo workspace, UserCounts users, int groups, SourceCounts sources,
            DocumentCounts documents, long chunks, long embeddedChunks, Instant lastSuccessfulSyncAt,
            int failedSyncsLast24h, Models models) {
    }

    @Operation(summary = "Workspace health: sources, indexing, people, models")
    @GetMapping("/overview")
    Overview overview(Authentication auth) {
        var a = admin(auth);
        var sources = sources(a.tenant());
        var status = indexing.status(a.tenant().id());
        var docs = status.documents();
        var userCounts = users.countByStatus(a.tenant().id());
        Instant lastSuccess = sources.stream().map(Source::lastSuccessAt).filter(Objects::nonNull)
                .max(Comparator.naturalOrder()).orElse(null);
        return new Overview(info(a.tenant()), new UserCounts(userCounts.get("active"), userCounts.get("disabled")),
                users.groups(a.tenant().id()).size(),
                new SourceCounts(sources.size(),
                        count(sources, "connected", "syncing"), count(sources, "failed"),
                        count(sources, "needs_authorization", "reauthorization_required")),
                new DocumentCounts(docs.getOrDefault("indexed", 0L),
                        docs.getOrDefault("pending", 0L) + docs.getOrDefault("processing", 0L),
                        docs.getOrDefault("failed", 0L)),
                status.chunks(), status.embeddedChunks(), lastSuccess,
                connectors.failedRunsSince(a.tenant().slug(), Instant.now().minus(24, ChronoUnit.HOURS)),
                new Models(embeddings.enabled() ? embeddings.model() : "off (keyword search only)", answerModel));
    }

    private static int count(List<Source> sources, String... statuses) {
        var wanted = List.of(statuses);
        return (int) sources.stream().filter(s -> wanted.contains(s.status())).count();
    }

    private WorkspaceInfo info(Tenant tenant) {
        return new WorkspaceInfo(tenant.slug(), tenant.name(), MeController.isDemo(connectors, tenant.slug()));
    }

    // --- integrations and sources ------------------------------------------------------------

    @Operation(summary = "Sources this workspace can connect, with the settings each one needs")
    @GetMapping("/integrations")
    List<Integrations.Integration> integrations(Authentication auth) {
        var a = admin(auth);
        return Integrations.catalog(sampleData(a.tenant()).isPresent(), Files.isDirectory(handbookRepo.resolve(".git")));
    }

    record SourceDocuments(long live, long indexed, long failed) {
    }

    /**
     * {@code status}: connected, syncing, failed, needs_authorization, reauthorization_required or
     * disabled. {@code account}: what it's connected to, in words.
     */
    record Source(UUID id, String type, String name, boolean enabled, String status, String authState, String account,
            Instant lastAttemptAt, Instant lastSuccessAt, String lastError, int consecutiveFailures,
            SourceDocuments documents, Map<String, Object> lastRun, Instant createdAt) {
    }

    @Operation(summary = "Connected sources with their sync and indexing state")
    @GetMapping("/connectors")
    List<Source> connectors(Authentication auth) {
        return sources(admin(auth).tenant());
    }

    private List<Source> sources(Tenant tenant) {
        var indexed = indexing.countsByConnector(tenant.id());
        return connectors.list(tenant.slug()).stream()
                .map(c -> source(c, indexed.getOrDefault(c.id(), Map.of())))
                .toList();
    }

    private static Source source(ConnectorView c, Map<String, Long> indexed) {
        var sync = c.sync();
        return new Source(c.id(), c.type(), c.name(), c.enabled(), status(c), c.authState(), account(c),
                sync.lastAttemptAt(), sync.lastSuccessAt(), sync.lastError(), sync.consecutiveFailures(),
                new SourceDocuments(c.documents().live(), indexed.getOrDefault("indexed", 0L),
                        indexed.getOrDefault("failed", 0L)),
                sync.lastRun(), c.createdAt());
    }

    static String status(ConnectorView c) {
        if (!c.enabled()) {
            return "disabled";
        }
        if ("reauthorization_required".equals(c.authState())) {
            return "reauthorization_required";
        }
        if ("pending".equals(c.authState())) {
            return "needs_authorization";
        }
        return switch (c.sync().status()) {
            case "running" -> "syncing";
            case "failed" -> "failed";
            // just connected: the first sync is queued, nothing is searchable yet
            default -> c.sync().lastSuccessAt() == null ? "syncing" : "connected";
        };
    }

    private static String account(ConnectorView c) {
        var config = c.config();
        return switch (c.type()) {
            case "gdrive" -> "drive".equals(config.get("corpus")) ? "Shared drive " + config.get("driveId")
                    : "Files of the authorizing account";
            case "slack" -> config.get("teamId") instanceof String team ? "Slack workspace " + team : null;
            case "confluence", "jira" -> (String) config.get("siteUrl");
            case Integrations.KAYZEN -> "Generated sample data";
            case Integrations.HANDBOOK -> "handbook.gitlab.com (public)";
            default -> null;
        };
    }

    record ConnectRequest(@NotBlank @Pattern(regexp = "[a-z][a-z0-9-]*") String type, @Size(max = 100) String name,
            Map<String, Object> config, Map<String, String> secrets) {

        @Override
        public String toString() {
            return "ConnectRequest[type=" + type + ", name=" + name + "]";
        }
    }

    /** {@code authorizeUrl}: where to send the admin next when the source uses OAuth, else null. */
    record Connected(Source connector, String authorizeUrl) {
    }

    @Operation(summary = "Connect a source; OAuth sources return the URL to authorize at, others start syncing")
    @PostMapping("/connectors")
    ResponseEntity<Connected> connect(Authentication auth, @Valid @RequestBody ConnectRequest req) {
        var a = admin(auth);
        var integration = Integrations.catalog(sampleData(a.tenant()).isPresent(),
                        Files.isDirectory(handbookRepo.resolve(".git"))).stream()
                .filter(i -> i.type().equals(req.type())).findFirst()
                .orElseThrow(() -> new ConnectorErrors.Invalid("unknown source type '" + req.type() + "'"));
        if (!"available".equals(integration.status())) {
            throw new ConnectorErrors.Invalid(integration.name() + " can't be connected to this workspace");
        }
        Map<String, Object> config = switch (req.type()) {
            // paths on this server: never taken from the request
            case Integrations.KAYZEN -> Map.of("path", sampleData(a.tenant()).orElseThrow().toString());
            case Integrations.HANDBOOK -> Map.of("repoPath", handbookRepo.toString());
            default -> normalize(integration, req.config());
        };
        String name = req.name() == null || req.name().isBlank() ? integration.name() : req.name().strip();
        var view = connectors.create(new CreateConnector(a.tenant().slug(), req.type(), name, config, req.secrets(),
                true, null));
        String authorizeUrl = null;
        if ("pending".equals(view.authState())) {
            authorizeUrl = connectors.authorizationUrl(view.id());
        } else {
            try {
                connectors.startSync(view.id(), false, "manual");
            } catch (ConnectorErrors.Busy busy) {
                // the server is at its sync limit; the scheduler starts the first sync shortly
            }
        }
        var created = connectors.get(view.id());
        return ResponseEntity.created(URI.create(ApiPaths.V1 + "/workspace/connectors/" + view.id()))
                .body(new Connected(source(created, Map.of()), authorizeUrl));
    }

    // form values arrive as strings; lists may also be comma separated, yes/no selects are "true"/"false"
    private static Map<String, Object> normalize(Integrations.Integration integration, Map<String, Object> config) {
        var out = new HashMap<String, Object>();
        if (config == null) {
            return out;
        }
        config.forEach((key, value) -> {
            if (value == null || value instanceof String s && s.isBlank()) {
                return;
            }
            var field = integration.fields().stream().filter(f -> f.key().equals(key)).findFirst();
            String type = field.map(Integrations.Field::type).orElse("text");
            if ("list".equals(type) && value instanceof String s) {
                out.put(key, Arrays.stream(s.split(",")).map(String::strip).filter(x -> !x.isEmpty()).toList());
            } else if ("select".equals(type) && ("true".equals(value) || "false".equals(value))) {
                out.put(key, Boolean.parseBoolean((String) value));
            } else {
                out.put(key, value instanceof String s ? s.strip() : value);
            }
        });
        return out;
    }

    @Operation(summary = "Start (or restart) the OAuth authorization of a source")
    @PostMapping("/connectors/{id}/authorize")
    Map<String, String> authorize(Authentication auth, @PathVariable UUID id) {
        own(admin(auth), id);
        return Map.of("url", connectors.authorizationUrl(id));
    }

    @Operation(summary = "Sync a source now (runs in the background)")
    @PostMapping("/connectors/{id}/sync")
    ResponseEntity<Map<String, Object>> sync(Authentication auth, @PathVariable UUID id) {
        own(admin(auth), id);
        connectors.startSync(id, false, "manual");
        return ResponseEntity.accepted().body(Map.of("connectorId", id, "status", "started"));
    }

    record UpdateRequest(@Size(min = 1, max = 100) String name, Boolean enabled) {
    }

    @Operation(summary = "Rename a source or pause/resume its syncing")
    @PatchMapping("/connectors/{id}")
    Source update(Authentication auth, @PathVariable UUID id, @Valid @RequestBody UpdateRequest req) {
        var a = admin(auth);
        own(a, id);
        var view = connectors.update(id, new UpdateConnector(req.name(), null, req.enabled(), null, null, false, false));
        return source(view, indexing.countsByConnector(a.tenant().id()).getOrDefault(id, Map.of()));
    }

    @Operation(summary = "Disconnect a source; its documents are removed from TeamBrain")
    @DeleteMapping("/connectors/{id}")
    ResponseEntity<Void> disconnect(Authentication auth, @PathVariable UUID id) {
        own(admin(auth), id);
        connectors.delete(id);
        return ResponseEntity.noContent().build();
    }

    @Operation(summary = "Recent syncs of a source")
    @GetMapping("/connectors/{id}/runs")
    List<Map<String, Object>> runs(Authentication auth, @PathVariable UUID id,
            @RequestParam(defaultValue = "20") int limit) {
        own(admin(auth), id);
        return connectors.runs(id, limit);
    }

    private void own(Admin a, UUID connectorId) {
        // another workspace's connector is reported exactly like one that doesn't exist
        if (!connectors.get(connectorId).tenant().equals(a.tenant().slug())) {
            throw new ConnectorErrors.NotFound(connectorId);
        }
    }

    /** A generated sample dataset made for this workspace, if this server has one. */
    private Optional<Path> sampleData(Tenant tenant) {
        if (sampleDataRoot == null || !Files.isDirectory(sampleDataRoot)) {
            return Optional.empty();
        }
        try (Stream<Path> dirs = Files.list(sampleDataRoot)) {
            return dirs.filter(d -> Files.isRegularFile(d.resolve("tenant.json")))
                    .filter(d -> tenant.slug().equals(slugOf(d)))
                    .findFirst();
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    private String slugOf(Path dataset) {
        try {
            JsonNode tenant = json.readTree(Files.readString(dataset.resolve("tenant.json")));
            return tenant.path("slug").asString();
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    // --- people ------------------------------------------------------------------------------

    @Operation(summary = "People in this workspace (synchronized from the identity provider)")
    @GetMapping("/users")
    List<Users.Member> users(Authentication auth, @RequestParam(required = false) @Size(max = 100) String q) {
        return users.members(admin(auth).tenant().id(), q, 500);
    }

    @Operation(summary = "Groups in this workspace with their direct member count")
    @GetMapping("/groups")
    List<Users.GroupSummary> groups(Authentication auth) {
        return users.groups(admin(auth).tenant().id());
    }

    record StatusRequest(@NotBlank @Pattern(regexp = "active|disabled") String status) {
    }

    @Operation(summary = "Disable or re-enable a person's access to TeamBrain")
    @PutMapping("/users/{id}/status")
    Users.Member setStatus(Authentication auth, @PathVariable UUID id, @Valid @RequestBody StatusRequest req) {
        var a = admin(auth);
        if (users.find(a.tenant().id(), id).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "user not found");
        }
        if (id.equals(a.user().ref().userId()) && "disabled".equals(req.status())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "you can't disable your own account");
        }
        var user = users.setStatus(a.tenant().id(), id, req.status());
        return users.members(a.tenant().id(), user.email(), 500).stream().filter(m -> m.id().equals(id)).findFirst()
                .orElseThrow();
    }

    @ExceptionHandler(ConnectorErrors.NotFound.class)
    ProblemDetail notFound(ConnectorErrors.NotFound e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.getMessage());
    }

    @ExceptionHandler(ConnectorErrors.Invalid.class)
    ProblemDetail invalid(ConnectorErrors.Invalid e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.getMessage());
    }

    @ExceptionHandler(ConnectorErrors.Conflict.class)
    ProblemDetail conflict(ConnectorErrors.Conflict e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, e.getMessage());
    }

    // --- knowledge graph -------------------------------------------------------------------

    record GraphFailure(UUID documentId, String title, String error, Instant updatedAt) {
    }

    record GraphStatus(Map<String, Long> entities, long relationships, long evidence, Map<String, Long> documents,
            Instant lastProcessedAt, String extractorVersion, long unresolvedMentions, List<GraphFailure> recentFailures) {
    }

    @Operation(summary = "Knowledge graph processing in this workspace: what was extracted, what's waiting, what failed")
    @GetMapping("/graph")
    GraphStatus graph(Authentication auth) {
        var a = admin(auth);
        var s = graph.status(a.tenant().id());
        // an admin sees the title of a failed document only if they could open it themselves
        var readable = documents.documents(a.user().ref(),
                s.recentFailures().stream().map(GraphProcessing.Failure::documentId).toList());
        var failures = s.recentFailures().stream().map(f -> new GraphFailure(f.documentId(),
                readable.containsKey(f.documentId()) ? readable.get(f.documentId()).title() : null, f.error(), f.updatedAt()))
                .toList();
        return new GraphStatus(s.entities(), s.relationships(), s.evidence(), s.documents(), s.lastProcessedAt(),
                s.extractorVersion(), s.unresolvedMentions(), failures);
    }

    @Operation(summary = "Extract the whole workspace again (after an extractor change); runs in the background")
    @PostMapping("/graph/reprocess")
    ResponseEntity<Map<String, Object>> reprocessGraph(Authentication auth) {
        var a = admin(auth);
        int queued = graph.reprocess(a.tenant().id());
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(Map.of("queued", queued));
    }

    // --- sensitive data ----------------------------------------------------------------------

    /**
     * {@code readable}: whether the admin can open the document themselves; only then are its title
     * and link included (like graph failures above). Findings are types, counts and passage numbers.
     */
    record SensitiveDocument(UUID documentId, boolean readable, String title, String url, String source,
            String severity, long scannedVersion, Instant scannedAt,
            List<SensitiveFindings.SensitiveFinding> findings) {
    }

    record SensitiveData(long scannedDocuments, long documentsWithFindings, Instant lastScannedAt,
            List<SensitiveDocument> documents) {
    }

    @Operation(summary = "Documents in which the sensitive-data scanner found secrets or personal data")
    @GetMapping("/sensitive-findings")
    SensitiveData sensitiveFindings(Authentication auth, @RequestParam(defaultValue = "100") int limit) {
        var a = admin(auth);
        var overview = sensitive.overview(a.tenant().id(), limit);
        var readable = documents.documents(a.user().ref(),
                overview.documents().stream().map(SensitiveFindings.DocumentFindings::documentId).toList());
        var docs = overview.documents().stream().map(d -> {
            var info = readable.get(d.documentId());
            return new SensitiveDocument(d.documentId(), info != null, info == null ? null : info.title(),
                    info == null ? null : info.url(), d.source(), d.severity(), d.scannedVersion(), d.scannedAt(),
                    d.findings());
        }).toList();
        return new SensitiveData(overview.scannedDocuments(), overview.documentsWithFindings(), overview.lastScannedAt(),
                docs);
    }

    // --- AI usage ----------------------------------------------------------------------------

    /** Model calls, tokens and active users of this workspace over the last {@code days} (1-90). */
    @Operation(summary = "AI usage of this workspace: model calls, prompt and completion tokens, by model")
    @GetMapping("/usage")
    AiUsage.Summary usage(Authentication auth, @RequestParam(defaultValue = "30") int days) {
        var a = admin(auth);
        int d = Math.min(Math.max(days, 1), 90);
        return usage.summary(a.tenant().id(), Instant.now().minus(java.time.Duration.ofDays(d)));
    }

    // --- agents and audit ------------------------------------------------------------------

    @Operation(summary = "Agent runs in the last day, runs in flight, proposed actions by status, and the limits in force")
    @GetMapping("/agents")
    Map<String, Object> agents(Authentication auth) {
        return agents.status(admin(auth).tenant().id());
    }

    record AuditEntry(long id, Instant occurredAt, String actor, String actorName, String action, String subjectType,
            String subjectId, Map<String, Object> details) {
    }

    /**
     * The workspace's audit trail: agent runs, tool calls, proposals and decisions, plus the security
     * events (identity links, status changes). {@code category}: agent, action, security, scanner (the
     * sensitive-data worker reading documents, one event per document) or all (everything but the
     * scanner, whose volume would bury the rest).
     */
    @Operation(summary = "Audit trail of this workspace (agent runs, actions, security events, scanner reads)")
    @GetMapping("/audit")
    List<AuditEntry> audit(Authentication auth, @RequestParam(defaultValue = "all") String category,
            @RequestParam(defaultValue = "100") int limit) {
        var a = admin(auth);
        int n = Math.min(Math.max(limit, 1), 500);
        var entries = switch (category) {
            case "all" -> audit.recentByGroup(a.tenant().id(), List.of("sensitive"), true, n);
            case "agent" -> audit.recentByGroup(a.tenant().id(), List.of("agent"), false, n);
            case "action" -> audit.recentByGroup(a.tenant().id(), List.of("action"), false, n);
            case "security" -> audit.recentByGroup(a.tenant().id(), List.of("agent", "action", "sensitive"), true, n);
            case "scanner" -> audit.recentByGroup(a.tenant().id(), List.of("sensitive"), false, n);
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "category must be all, agent, action, security or scanner");
        };
        var names = new HashMap<String, String>();
        return entries.stream()
                .map(e -> new AuditEntry(e.id(), e.occurredAt(), e.actor(), actorName(a.tenant().id(), e.actor(), names), e.action(),
                        e.subjectType(), e.subjectId(), e.details()))
                .toList();
    }

    // "user:<id>" -> the person's name, for the admin reading the trail
    private String actorName(UUID tenantId, String actor, Map<String, String> cache) {
        if (actor == null || !actor.startsWith("user:")) {
            return actor;
        }
        return cache.computeIfAbsent(actor, k -> {
            try {
                return users.find(tenantId, UUID.fromString(k.substring(5))).map(Users.User::displayName).orElse(k);
            } catch (IllegalArgumentException e) {
                return k;
            }
        });
    }
}
