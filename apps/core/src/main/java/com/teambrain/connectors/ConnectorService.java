package com.teambrain.connectors;

import com.teambrain.connectors.internal.ConnectorLocks;
import com.teambrain.connectors.internal.ConnectorRepository;
import com.teambrain.connectors.internal.ConnectorsProperties;
import com.teambrain.connectors.internal.SecretCipher;
import com.teambrain.connectors.internal.SyncEngine;
import com.teambrain.connectors.spi.ConnectorDefinition;
import com.teambrain.connectors.spi.ConnectorFactory;
import com.teambrain.connectors.spi.SecretResolver;
import com.teambrain.identity.Tenant;
import com.teambrain.identity.Tenants;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Registering connectors and running their syncs. */
@Service
public class ConnectorService {

    private static final Logger log = LoggerFactory.getLogger(ConnectorService.class);

    // config keys that look like credentials; those belong in secrets
    private static final Pattern SECRET_LIKE = Pattern.compile(
            "(?i).*(password|secret|token|api[-_]?key|access[-_]?key|private[-_]?key|credential).*");

    private final ConnectorRepository repository;
    private final Map<String, ConnectorFactory> factories;
    private final Tenants tenants;
    private final SecretCipher cipher;
    private final ConnectorLocks locks;
    private final SyncEngine engine;
    private final ExecutorService executor;
    private final ConnectorsProperties props;
    private final Clock clock;

    ConnectorService(ConnectorRepository repository, List<ConnectorFactory> factories, Tenants tenants,
            SecretCipher cipher, ConnectorLocks locks, SyncEngine engine,
            @Qualifier("connectorSyncExecutor") ExecutorService executor, ConnectorsProperties props, Clock clock) {
        this.repository = repository;
        this.factories = factories.stream().collect(Collectors.toMap(ConnectorFactory::type, Function.identity()));
        this.tenants = tenants;
        this.cipher = cipher;
        this.locks = locks;
        this.engine = engine;
        this.executor = executor;
        this.props = props;
        this.clock = clock;
    }

    @Transactional
    public ConnectorView create(CreateConnector req) {
        Tenant tenant = tenants.findBySlug(req.tenant())
                .orElseThrow(() -> new ConnectorErrors.Invalid("unknown tenant '" + req.tenant() + "'"));
        ConnectorFactory factory = factories.get(req.type());
        if (factory == null) {
            throw new ConnectorErrors.Invalid("unknown connector type '" + req.type() + "', expected one of "
                    + factories.keySet().stream().sorted().toList());
        }
        var secretLike = req.config().keySet().stream().filter(k -> SECRET_LIKE.matcher(k).matches()).sorted().toList();
        if (!secretLike.isEmpty()) {
            throw new ConnectorErrors.Invalid("config keys " + secretLike + " look like credentials; send them in "
                    + "'secrets' so they are stored encrypted");
        }
        try {
            factory.validate(req.config());
        } catch (IllegalArgumentException e) {
            throw new ConnectorErrors.Invalid(e.getMessage());
        }
        // one connector per type per tenant: the type is also the document source, so two
        // connectors of the same type would write into each other's documents
        if (repository.existsForType(tenant.id(), req.type())) {
            throw new ConnectorErrors.Conflict("tenant '" + tenant.slug() + "' already has a '" + req.type()
                    + "' connector");
        }
        if (!req.secrets().isEmpty() && !cipher.configured()) {
            throw new ConnectorErrors.Invalid("this server has no TEAMBRAIN_SECRETS_KEY, so it can't store secrets");
        }
        UUID id = repository.insert(tenant.id(), req.type(), req.name(), req.config(), req.enabled(),
                req.syncIntervalSeconds());
        req.secrets().forEach((name, value) ->
                repository.putSecret(id, tenant.id(), name, cipher.encrypt(aad(id, name), value)));
        log.info("Registered connector {} ({}) for tenant {}", req.name(), req.type(), tenant.slug());
        return get(id);
    }

    public ConnectorView get(UUID id) {
        return repository.find(id).orElseThrow(() -> new ConnectorErrors.NotFound(id)).view();
    }

    public List<ConnectorView> list(String tenantSlug) {
        return repository.list(tenantSlug).stream().map(ConnectorRepository.Row::view).toList();
    }

    /** Creates the connector if the tenant doesn't have one of this type yet; returns it either way. */
    public ConnectorView ensure(CreateConnector req) {
        Tenant tenant = tenants.findBySlug(req.tenant())
                .orElseThrow(() -> new ConnectorErrors.Invalid("unknown tenant '" + req.tenant() + "'"));
        return repository.findByTenantAndType(tenant.id(), req.type())
                .map(ConnectorRepository.Row::view)
                .orElseGet(() -> create(req));
    }

    /** Starts a sync in the background. Throws Conflict if it's disabled or already running. */
    public void startSync(UUID id) {
        var row = repository.find(id).orElseThrow(() -> new ConnectorErrors.NotFound(id));
        if (!row.view().enabled()) {
            throw new ConnectorErrors.Conflict("connector is disabled");
        }
        var lock = locks.tryAcquire(id).orElseThrow(() -> new ConnectorErrors.Conflict("a sync is already running"));
        try {
            executor.submit(() -> {
                try (lock) {
                    runLocked(row.definition());
                }
            });
        } catch (RuntimeException e) {
            lock.close();
            throw e;
        }
    }

    /** Runs a sync in the calling thread and waits for it (tasks and tests). */
    public SyncResult syncNow(UUID id) {
        var row = repository.find(id).orElseThrow(() -> new ConnectorErrors.NotFound(id));
        var lock = locks.tryAcquire(id).orElseThrow(() -> new ConnectorErrors.Conflict("a sync is already running"));
        try {
            return runLocked(row.definition());
        } finally {
            lock.close();
        }
    }

    /** Starts every enabled connector that is due. Connectors locked elsewhere are skipped. */
    public int startDueSyncs() {
        int started = 0;
        for (UUID id : repository.findDue(props.defaultSyncInterval(), clock.instant())) {
            var lock = locks.tryAcquire(id);
            if (lock.isEmpty()) {
                continue;
            }
            var row = repository.find(id);
            if (row.isEmpty()) {
                lock.get().close();
                continue;
            }
            executor.submit(() -> {
                try {
                    runLocked(row.get().definition());
                } finally {
                    lock.get().close();
                }
            });
            started++;
        }
        return started;
    }

    private SyncResult runLocked(ConnectorDefinition def) {
        List<String> secretValues = new ArrayList<>();
        SecretResolver secrets = name -> repository.secret(def.id(), name).map(enc -> {
            String value = cipher.decrypt(aad(def.id(), name), enc);
            secretValues.add(value);
            return value;
        });
        var factory = factories.get(def.type());
        if (factory == null) {
            throw new IllegalStateException("no connector implementation for type " + def.type());
        }
        return engine.run(def, factory.create(def, secrets), secretValues);
    }

    private static String aad(UUID connectorId, String name) {
        return connectorId + ":" + name;
    }
}
