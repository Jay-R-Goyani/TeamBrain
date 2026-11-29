package com.teambrain.connectors;

import com.teambrain.connectors.internal.ConnectorLocks;
import com.teambrain.connectors.internal.ConnectorRepository;
import com.teambrain.connectors.internal.ConnectorRepository.Row;
import com.teambrain.connectors.internal.ConnectorsProperties;
import com.teambrain.connectors.internal.OAuthTokens;
import com.teambrain.connectors.internal.SecretStore;
import com.teambrain.connectors.internal.SyncEngine;
import com.teambrain.connectors.spi.ConnectionTest;
import com.teambrain.connectors.spi.ConnectorDefinition;
import com.teambrain.connectors.spi.ConnectorException;
import com.teambrain.connectors.spi.ConnectorFactory;
import com.teambrain.connectors.spi.Credentials;
import com.teambrain.connectors.spi.SourcePermissions;
import com.teambrain.connectors.spi.SyncContext;
import com.teambrain.documents.Documents;
import com.teambrain.documents.SourcePermissionCheck;
import com.teambrain.identity.Tenant;
import com.teambrain.identity.Tenants;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ConnectorService {

    private static final Logger log = LoggerFactory.getLogger(ConnectorService.class);

    // config keys that look like credentials belong in secrets
    private static final Pattern SECRET_LIKE = Pattern.compile(
            "(?i).*(password|secret|token|api[-_]?key|access[-_]?key|private[-_]?key|credential).*");

    private final ConnectorRepository repository;
    private final Map<String, ConnectorFactory> factories;
    private final Tenants tenants;
    private final SecretStore secrets;
    private final OAuthTokens oauth;
    private final ConnectorLocks locks;
    private final SyncEngine engine;
    private final Documents documents;
    private final ExecutorService executor;
    private final ConnectorsProperties props;
    private final Clock clock;
    // syncs this instance's scheduler has running
    private final AtomicInteger scheduled = new AtomicInteger();

    ConnectorService(ConnectorRepository repository, List<ConnectorFactory> factories, Tenants tenants,
            SecretStore secrets, OAuthTokens oauth, ConnectorLocks locks, SyncEngine engine, Documents documents,
            @Qualifier("connectorSyncExecutor") ExecutorService executor, ConnectorsProperties props, Clock clock) {
        this.repository = repository;
        this.factories = factories.stream().collect(Collectors.toMap(ConnectorFactory::type, Function.identity()));
        this.tenants = tenants;
        this.secrets = secrets;
        this.oauth = oauth;
        this.locks = locks;
        this.engine = engine;
        this.documents = documents;
        this.executor = executor;
        this.props = props;
        this.clock = clock;
    }

    // --- registration ---------------------------------------------------------------------

    @Transactional
    public ConnectorView create(CreateConnector req) {
        Tenant tenant = tenants.findBySlug(req.tenant())
                .orElseThrow(() -> new ConnectorErrors.Invalid("unknown tenant '" + req.tenant() + "'"));
        ConnectorFactory factory = factory(req.type());
        validateConfig(factory, req.config());
        // the type is also the document source, so two connectors of one type would share documents
        if (repository.existsForType(tenant.id(), req.type())) {
            throw new ConnectorErrors.Conflict("tenant '" + tenant.slug() + "' already has a '" + req.type()
                    + "' connector");
        }
        checkSecretNames(req.secrets());
        if (!req.secrets().isEmpty() && !secrets.configured()) {
            throw new ConnectorErrors.Invalid("this server has no TEAMBRAIN_SECRETS_KEY, so it can't store secrets");
        }
        UUID id = repository.insert(tenant.id(), req.type(), req.name(), req.config(), req.enabled(),
                req.syncIntervalSeconds(), req.reconcileIntervalSeconds(), "not_required");
        req.secrets().forEach((name, value) -> secrets.put(id, name, value));
        var def = row(id).definition();
        if (factory.oauth(def) != null) {
            repository.setAuthState(id, "pending");
        }
        log.info("Registered connector {} ({}) for tenant {}", req.name(), req.type(), tenant.slug());
        return get(id);
    }

    @Transactional
    public ConnectorView update(UUID id, UpdateConnector patch) {
        Row row = row(id);
        if (patch.config() != null) {
            validateConfig(factory(row.definition().type()), patch.config());
        }
        repository.update(id, patch.name(), patch.config(), patch.enabled(), patch.syncIntervalSeconds(),
                patch.reconcileIntervalSeconds(), patch.clearSyncInterval(), patch.clearReconcileInterval());
        return get(id);
    }

    @Transactional
    public ConnectorView putSecrets(UUID id, Map<String, String> values) {
        row(id);
        checkSecretNames(values);
        if (!secrets.configured()) {
            throw new ConnectorErrors.Invalid("this server has no TEAMBRAIN_SECRETS_KEY, so it can't store secrets");
        }
        values.forEach((name, value) -> secrets.put(id, name, value));
        return get(id);
    }

    /** Ensures the connector exists (by tenant + type); returns it. */
    public ConnectorView ensure(CreateConnector req) {
        Tenant tenant = tenants.findBySlug(req.tenant())
                .orElseThrow(() -> new ConnectorErrors.Invalid("unknown tenant '" + req.tenant() + "'"));
        return repository.findByTenantAndType(tenant.id(), req.type()).map(this::view).orElseGet(() -> create(req));
    }

    /**
     * Removes a connector. Its documents are tombstoned first (DELETED events go out), so nothing
     * it ingested stays readable with permissions nobody keeps up to date anymore.
     */
    public int delete(UUID id) {
        Row row = row(id);
        var lock = locks.tryAcquire(id).orElseThrow(() -> new ConnectorErrors.Conflict("a sync is running; try again"));
        try {
            int deleted = documents.deleteAll(row.definition().tenantId(), row.definition().type(), id);
            repository.delete(id);
            log.info("Removed connector {} ({}); {} documents deleted", row.definition().name(),
                    row.definition().type(), deleted);
            return deleted;
        } finally {
            lock.close();
        }
    }

    public ConnectorView get(UUID id) {
        return view(row(id));
    }

    public List<ConnectorView> list(String tenantSlug) {
        return repository.list(tenantSlug).stream().map(this::view).toList();
    }

    public List<Map<String, Object>> runs(UUID id, int limit) {
        row(id);
        return repository.runs(id, Math.min(Math.max(limit, 1), 200));
    }

    // --- OAuth ----------------------------------------------------------------------------

    /** Syncs of the tenant's connectors that failed since {@code since}. */
    public int failedRunsSince(String tenantSlug, Instant since) {
        return tenants.findBySlug(tenantSlug).map(t -> repository.failedRunsSince(t.id(), since)).orElse(0);
    }

    public String authorizationUrl(UUID id) {
        Row row = row(id);
        var spec = factory(row.definition().type()).oauth(row.definition());
        if (spec == null) {
            throw new ConnectorErrors.Invalid("this connector doesn't use OAuth (check config.authMode)");
        }
        if (secrets.get(id, "clientSecret").isEmpty()) {
            throw new ConnectorErrors.Invalid("set the 'clientSecret' secret before authorizing");
        }
        if (!"authorized".equals(row.authState())) {
            repository.setAuthState(id, "pending");
        }
        return oauth.authorizationUrl(row.definition(), spec);
    }

    /** OAuth redirect target: validates the state, exchanges the code, stores the tokens. */
    public ConnectorView completeAuthorization(String state, String code) {
        UUID id;
        try {
            id = oauth.consumeState(state);
        } catch (IllegalArgumentException e) {
            throw new ConnectorErrors.Invalid(e.getMessage());
        }
        Row row = row(id);
        var spec = factory(row.definition().type()).oauth(row.definition());
        try {
            var token = oauth.exchange(row.definition(), spec, code);
            if ("slack".equals(spec.provider()) && token.path("team").hasNonNull("id")) {
                repository.mergeConfig(id, Map.of("teamId", token.path("team").path("id").asString()));
            }
        } catch (ConnectorException e) {
            repository.setAuthState(id, "reauthorization_required");
            throw new ConnectorErrors.Invalid("authorization failed: " + e.getMessage());
        }
        log.info("Connector {} authorized", row.definition().name());
        return get(id);
    }

    // --- syncing --------------------------------------------------------------------------

    public ConnectionTest testConnection(UUID id) {
        Row row = row(id);
        var values = new CopyOnWriteArrayList<String>();
        try {
            return factory(row.definition().type()).create(row.definition(), credentials(row.definition(), values))
                    .testConnection();
        } catch (ConnectorException e) {
            if (e.kind() == ConnectorException.Kind.AUTH) {
                repository.setAuthState(id, "reauthorization_required");
            }
            return ConnectionTest.failed(redact(e.getMessage(), values));
        } catch (RuntimeException e) {
            return ConnectionTest.failed(redact(e.getClass().getSimpleName() + ": " + e.getMessage(), values));
        }
    }

    /**
     * One document's permissions straight from its source, for the late permission check. Never
     * throws: anything that stops us asking is UNAVAILABLE, which the caller treats as a denial.
     */
    SourcePermissionCheck.Result checkPermissions(UUID tenantId, UUID connectorId, String externalId) {
        var row = repository.find(connectorId).orElse(null);
        if (row == null || !row.definition().tenantId().equals(tenantId)) {
            return SourcePermissionCheck.Result.unavailable("no such connector in this tenant");
        }
        var def = row.definition();
        if (!row.enabled()) {
            return SourcePermissionCheck.Result.unavailable("connector disabled");
        }
        var factory = factories.get(def.type());
        if (factory == null) {
            return SourcePermissionCheck.Result.unavailable("unknown connector type");
        }
        if (factory.oauth(def) != null && !"authorized".equals(row.authState())) {
            return SourcePermissionCheck.Result.unavailable("connector not authorized");
        }
        var connector = factory.create(def, credentials(def, new CopyOnWriteArrayList<>()));
        if (!connector.checksPermissions()) {
            return SourcePermissionCheck.Result.unsupported();
        }
        var ctx = new SyncContext(def.id(), def.tenantSlug(), clock.instant(), SyncContext.Mode.INCREMENTAL,
                UUID.randomUUID(), List.of());
        try {
            SourcePermissions p = connector.currentPermissions(externalId, ctx);
            if (!p.exists()) {
                return SourcePermissionCheck.Result.gone();
            }
            p.acl().requireTenant(def.tenantSlug());
            return SourcePermissionCheck.Result.current(p.acl(), p.complete(), p.note());
        } catch (ConnectorException e) {
            if (e.kind() == ConnectorException.Kind.AUTH) {
                repository.setAuthState(def.id(), "reauthorization_required");
            }
            return SourcePermissionCheck.Result.unavailable("source error: " + e.kind().name().toLowerCase());
        } catch (IllegalArgumentException e) {
            return SourcePermissionCheck.Result.unavailable("source returned principals of another tenant");
        } catch (RuntimeException e) {
            return SourcePermissionCheck.Result.unavailable(e.getClass().getSimpleName());
        }
    }

    /** Starts a sync in the background. Conflict if it's disabled, unauthorized or already running. */
    public void startSync(UUID id, boolean reconcile, String trigger) {
        Row row = row(id);
        checkRunnable(row);
        var lock = locks.tryAcquire(id).orElseThrow(() -> new ConnectorErrors.Conflict("a sync is already running"));
        try {
            executor.submit(() -> {
                try {
                    runLocked(row.definition(), reconcile, trigger);
                } finally {
                    lock.close();
                }
            });
        } catch (RuntimeException e) {
            lock.close();
            throw e;
        }
    }

    public void startSync(UUID id) {
        startSync(id, false, "manual");
    }

    /** Runs a sync in the calling thread (tasks and tests). */
    public SyncResult syncNow(UUID id, boolean reconcile) {
        Row row = row(id);
        checkRunnable(row);
        var lock = locks.tryAcquire(id).orElseThrow(() -> new ConnectorErrors.Conflict("a sync is already running"));
        try {
            return runLocked(row.definition(), reconcile, "manual");
        } finally {
            lock.close();
        }
    }

    public SyncResult syncNow(UUID id) {
        return syncNow(id, false);
    }

    /** Scheduler entry point: starts whatever is due. Connectors locked elsewhere are skipped. */
    public int startDueSyncs() {
        int started = 0;
        Instant now = clock.instant();
        for (Row row : repository.enabled()) {
            if (scheduled.get() >= props.scheduler().maxConcurrentSyncs()) {
                break;  // the rest are still due on the next tick
            }
            var factory = factories.get(row.definition().type());
            if (factory == null || (factory.oauth(row.definition()) != null && !"authorized".equals(row.authState()))) {
                continue;
            }
            Boolean reconcile = due(row, factory, now);
            if (reconcile == null) {
                continue;
            }
            Optional<ConnectorLocks.Lock> lock;
            try {
                lock = locks.tryAcquire(row.definition().id());
            } catch (IllegalStateException e) {
                log.warn("Scheduler couldn't get a database connection for a sync lock; trying again next tick");
                break;
            }
            if (lock.isEmpty()) {
                continue;
            }
            scheduled.incrementAndGet();
            executor.submit(() -> {
                try {
                    runLocked(row.definition(), reconcile, "schedule");
                } finally {
                    lock.get().close();
                    scheduled.decrementAndGet();
                }
            });
            started++;
        }
        return started;
    }

    /** null = nothing due; true = reconcile; false = incremental. */
    private Boolean due(Row row, ConnectorFactory factory, Instant now) {
        var sync = row.sync();
        Duration reconcileEvery = row.reconcileIntervalSeconds() != null
                ? Duration.ofSeconds(row.reconcileIntervalSeconds()) : factory.defaultReconcileInterval();
        if (reconcileEvery != null && sync.lastSuccessAt() != null) {
            Instant last = sync.lastReconcileSuccessAt() != null ? sync.lastReconcileSuccessAt() : sync.lastSuccessAt();
            if (!last.plus(reconcileEvery).isAfter(now)) {
                return true;
            }
        }
        Duration every = row.syncIntervalSeconds() != null ? Duration.ofSeconds(row.syncIntervalSeconds())
                : Optional.ofNullable(factory.defaultSyncInterval()).orElse(props.defaultSyncInterval());
        if (sync.lastAttemptAt() == null || !sync.lastAttemptAt().plus(every).isAfter(now)
                || repository.hasPendingWebhooks(row.definition().id())) {
            return false;
        }
        return null;
    }

    private SyncResult runLocked(ConnectorDefinition def, boolean reconcile, String trigger) {
        var values = new CopyOnWriteArrayList<String>();
        var factory = factory(def.type());
        var connector = factory.create(def, credentials(def, values));
        return engine.run(def, connector, values, reconcile, trigger, factory.incrementalSyncTracksPermissions());
    }

    private Credentials credentials(ConnectorDefinition def, List<String> decrypted) {
        var spec = factory(def.type()).oauth(def);
        return new Credentials() {
            @Override
            public Optional<String> get(String name) {
                var value = secrets.get(def.id(), name);
                value.ifPresent(decrypted::add);
                return value;
            }

            @Override
            public String accessToken() throws ConnectorException {
                if (spec == null) {
                    throw ConnectorException.auth("this connector has no OAuth authorization");
                }
                String token = oauth.accessToken(def, spec);
                decrypted.add(token);
                return token;
            }

            @Override
            public void invalidateAccessToken() {
                oauth.expireAccessToken(def.id());
            }
        };
    }

    private void checkRunnable(Row row) {
        if (!row.enabled()) {
            throw new ConnectorErrors.Conflict("connector is disabled");
        }
        if (factory(row.definition().type()).oauth(row.definition()) != null && !"authorized".equals(row.authState())) {
            throw new ConnectorErrors.Conflict("connector isn't authorized (state: " + row.authState() + ")");
        }
    }

    // --- helpers ----------------------------------------------------------------------------

    private Row row(UUID id) {
        return repository.find(id).orElseThrow(() -> new ConnectorErrors.NotFound(id));
    }

    private ConnectorFactory factory(String type) {
        var f = factories.get(type);
        if (f == null) {
            throw new ConnectorErrors.Invalid("unknown connector type '" + type + "', expected one of "
                    + factories.keySet().stream().sorted().toList());
        }
        return f;
    }

    private void validateConfig(ConnectorFactory factory, Map<String, Object> config) {
        var secretLike = config.keySet().stream().filter(k -> SECRET_LIKE.matcher(k).matches()).sorted().toList();
        if (!secretLike.isEmpty()) {
            throw new ConnectorErrors.Invalid("config keys " + secretLike + " look like credentials; send them in "
                    + "'secrets' so they are stored encrypted");
        }
        try {
            factory.validate(config);
        } catch (IllegalArgumentException e) {
            throw new ConnectorErrors.Invalid(e.getMessage());
        }
    }

    private static void checkSecretNames(Map<String, String> values) {
        for (String name : values.keySet()) {
            if (name.startsWith("oauth.") || !name.matches("[A-Za-z][A-Za-z0-9_.-]{0,63}")) {
                throw new ConnectorErrors.Invalid("invalid secret name '" + name + "'");
            }
        }
    }

    private ConnectorView view(Row row) {
        var def = row.definition();
        var factory = factories.get(def.type());
        var missing = new ArrayList<String>();
        if (factory != null) {
            for (String s : factory.requiredSecrets(def.config())) {
                if (!row.secretNames().contains(s)) {
                    missing.add(s);
                }
            }
        }
        return new ConnectorView(def.id(), def.tenantSlug(), def.type(), def.name(), def.config(), row.enabled(),
                row.syncIntervalSeconds(), row.reconcileIntervalSeconds(), row.authState(), row.secretNames(), missing,
                factory == null ? List.of() : factory.requiredScopes(def.config()), row.sync(), row.documents(),
                row.createdAt());
    }

    private static String redact(String message, List<String> values) {
        for (String v : values) {
            if (v != null && v.length() >= 4) {
                message = message.replace(v, "****");
            }
        }
        return message;
    }
}
