package com.teambrain.admin.internal;

import com.teambrain.connectors.ConnectorService;
import com.teambrain.connectors.CreateConnector;
import com.teambrain.connectors.SyncResult;
import com.teambrain.identity.IdentityImport;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * One-shot local development tasks, run with {@code --teambrain.task=<name>} (see the
 * Makefile's seed/ingest targets). The application exits when the task finishes.
 */
@Component
@ConditionalOnExpression("'${teambrain.task:}' != ''")
class DevTasks implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DevTasks.class);

    private final String task;
    private final Path acmeDir;
    private final Path handbookRepo;
    private final IdentityImport identityImport;
    private final ConnectorService connectors;
    private final JsonMapper json;
    private final ConfigurableApplicationContext context;

    DevTasks(@Value("${teambrain.task}") String task, @Value("${teambrain.acme.data-dir}") Path acmeDir,
            @Value("${teambrain.handbook.repo-path}") Path handbookRepo, IdentityImport identityImport,
            ConnectorService connectors, JsonMapper json, ConfigurableApplicationContext context) {
        this.task = task;
        this.acmeDir = acmeDir.toAbsolutePath().normalize();
        this.handbookRepo = handbookRepo.toAbsolutePath().normalize();
        this.identityImport = identityImport;
        this.connectors = connectors;
        this.json = json;
        this.context = context;
    }

    @Override
    public void run(ApplicationArguments args) {
        int code = 0;
        try {
            switch (task) {
                case "seed" -> seed();
                case "ingest" -> code = ingest();
                default -> throw new IllegalArgumentException("unknown task '" + task + "' (expected: seed, ingest)");
            }
        } catch (RuntimeException e) {
            log.error("Task '{}' failed: {}", task, e.getMessage());
            code = 1;
        }
        int exit = code;
        System.exit(SpringApplication.exit(context, () -> exit));
    }

    private void seed() {
        var files = new AcmeIdentityFiles(acmeDir, json);
        var tenant = files.tenant();
        var result = identityImport.importSnapshot(tenant.slug(), tenant.name(), files.snapshot());
        log.info("Seeded tenant '{}' ({}): {} users, {} groups, {} memberships ({} added, {} removed)",
                result.tenant().slug(), result.tenant().id(), result.users(), result.groups(), result.memberships(),
                result.membershipsAdded(), result.membershipsRemoved());
    }

    /** Registers the Acme (and, if cloned, handbook) connectors for the Acme tenant and syncs them once. */
    private int ingest() {
        String tenant = new AcmeIdentityFiles(acmeDir, json).tenant().slug();
        int failures = 0;
        var acme = connectors.ensure(new CreateConnector(tenant, "acme", "Acme Retail",
                Map.of("path", acmeDir.toString()), Map.of(), true, null));
        failures += report("Acme Retail", connectors.syncNow(acme.id()));

        if (Files.isDirectory(handbookRepo.resolve(".git"))) {
            var handbook = connectors.ensure(new CreateConnector(tenant, "gitlab-handbook", "GitLab Handbook",
                    Map.of("repoPath", handbookRepo.toString()), Map.of(), true, null));
            failures += report("GitLab Handbook", connectors.syncNow(handbook.id()));
        } else {
            log.info("No handbook clone at {}; skipping it (make handbook-clone)", handbookRepo);
        }
        return failures == 0 ? 0 : 1;
    }

    private int report(String name, SyncResult result) {
        if (result.status() == SyncResult.Status.SUCCEEDED) {
            log.info("{}: {}", name, result.stats().toMap());
            return 0;
        }
        log.error("{}: sync failed: {}", name, result.error());
        return 1;
    }
}
