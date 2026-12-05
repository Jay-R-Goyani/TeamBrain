package com.teambrain.identity;

import io.micrometer.core.instrument.MeterRegistry;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Just-in-time accounts for a real company's employees: the first time someone signs in with a token
 * whose tenant claim names an active workspace, they get a TeamBrain user, or an imported user with the
 * same verified email is bound to their sign-in. Their source accounts (Slack, Atlassian, Google) are
 * then mapped by verified email, which is what lets them read what those tools share with them.
 *
 * <p>Never re-binds: a user already bound to another subject keeps it, and the sign-in is refused.
 * Disabled users stay disabled. Only verified emails count.
 */
@Service
public class UserProvisioning {

    private static final Logger log = LoggerFactory.getLogger("teambrain.security");

    private final JdbcClient jdbc;
    private final Users users;
    private final SourceIdentities sourceIdentities;
    private final ApplicationEventPublisher events;
    private final TransactionTemplate tx;
    private final MeterRegistry meters;

    UserProvisioning(JdbcClient jdbc, Users users, SourceIdentities sourceIdentities, ApplicationEventPublisher events,
            TransactionTemplate tx, MeterRegistry meters) {
        this.meters = meters;
        this.jdbc = jdbc;
        this.users = users;
        this.sourceIdentities = sourceIdentities;
        this.events = events;
        this.tx = tx;
    }

    /** Verified claims from a sign-in token. */
    public record SignIn(String subject, String email, boolean emailVerified, String displayName) {
    }

    /** The user for this sign-in, creating or binding it if needed; empty if that isn't allowed. */
    public Optional<Users.User> provision(UUID tenantId, SignIn signIn) {
        if (signIn.subject() == null || signIn.subject().isBlank() || signIn.email() == null
                || !signIn.emailVerified() || !signIn.email().contains("@")) {
            meters.counter("teambrain.users.provisioned", "outcome", "refused_unverified").increment();
            return Optional.empty();
        }
        String email = signIn.email().strip().toLowerCase(Locale.ROOT);
        String name = signIn.displayName() == null || signIn.displayName().isBlank() ? email
                : signIn.displayName().strip();
        // two first requests of the same person can race: the loser re-reads what the winner wrote
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                var result = tx.execute(s -> bindOrCreate(tenantId, signIn.subject(), email, name));
                return result == null ? Optional.empty() : result;
            } catch (DuplicateKeyException e) {
                log.debug("provisioning race for a new user, retrying");
            }
        }
        return users.findBySubject(tenantId, signIn.subject());
    }

    private Optional<Users.User> bindOrCreate(UUID tenantId, String subject, String email, String name) {
        var existing = users.findBySubject(tenantId, subject);
        if (existing.isPresent()) {
            return existing;
        }
        var byEmail = jdbc.sql("SELECT id, idp_subject FROM app_user WHERE tenant_id = ? AND email = ? FOR UPDATE")
                .params(tenantId, email)
                .query((rs, n) -> new Object[] {rs.getObject(1, UUID.class), rs.getString(2)})
                .optional();
        UUID userId;
        String method;
        if (byEmail.isPresent()) {
            if (byEmail.get()[1] != null) {
                // the address belongs to someone already signed in under another subject: never take it over
                log.warn("sign-in refused: email bound to another subject (tenant {})", tenantId);
                meters.counter("teambrain.users.provisioned", "outcome", "refused_taken").increment();
                return Optional.empty();
            }
            userId = (UUID) byEmail.get()[0];
            jdbc.sql("UPDATE app_user SET idp_subject = ?, updated_at = now() WHERE tenant_id = ? AND id = ?")
                    .params(subject, tenantId, userId).update();
            method = "linked";
        } else {
            userId = jdbc.sql("""
                    INSERT INTO app_user (tenant_id, idp_subject, email, display_name, attributes)
                    VALUES (?, ?, ?, ?, '{"provisioned": "sign-in"}'::jsonb) RETURNING id""")
                    .params(tenantId, subject, email, name).query(UUID.class).single();
            method = "created";
        }
        events.publishEvent(new UserProvisioned(tenantId, userId, method));
        meters.counter("teambrain.users.provisioned", "outcome", method).increment();
        // their source accounts may have been waiting for a TeamBrain user with this address
        sourceIdentities.remapEmail(tenantId, email);
        log.info("user provisioned (tenant {}, user {}, {})", tenantId, userId, method);
        return users.find(tenantId, userId);
    }
}
