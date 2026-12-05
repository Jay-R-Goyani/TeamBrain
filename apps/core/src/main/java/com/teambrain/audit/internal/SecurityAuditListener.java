package com.teambrain.audit.internal;

import com.teambrain.audit.AuditLog;
import com.teambrain.identity.AccessChange;
import com.teambrain.identity.MembershipChanged;
import com.teambrain.identity.SourceAccountChanged;
import com.teambrain.identity.TenantStatusChanged;
import com.teambrain.identity.UserLinked;
import com.teambrain.identity.UserStatusChanged;
import com.teambrain.identity.UserProvisioned;
import com.teambrain.identity.UserUnlinked;
import com.teambrain.permissions.SecurityEvent;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

/*
 * Identity changes are recorded inside the transaction that made them, so the audit trail and
 * the change commit (or roll back) together. Security events from the read path are written
 * as they happen; a failure there is logged and doesn't affect the decision already made.
 */
@Component
class SecurityAuditListener {

    private static final Logger log = LoggerFactory.getLogger(SecurityAuditListener.class);

    private final AuditLog audit;

    SecurityAuditListener(AuditLog audit) {
        this.audit = audit;
    }

    @EventListener
    void on(AccessChange change) {
        String actor = actor();
        switch (change) {
            case UserLinked e -> audit.record(e.tenantId(), actor, "identity.linked", "source_identity",
                    e.identityId().toString(), Map.of("user", e.userId().toString(), "source", e.source(),
                            "method", String.valueOf(e.method())));
            case UserUnlinked e -> audit.record(e.tenantId(), actor, "identity.unlinked", "source_identity",
                    e.identityId().toString(), Map.of("user", e.userId().toString(), "source", e.source(),
                            "reason", e.reason()));
            case UserStatusChanged e -> audit.record(e.tenantId(), actor, "user.status_changed", "user",
                    e.userId().toString(), Map.of("status", e.status()));
            case SourceAccountChanged e -> audit.record(e.tenantId(), actor, "identity.account_status_changed",
                    "source_identity", e.identityId().toString(), Map.of("user", e.userId().toString(),
                            "source", e.source(), "status", e.status()));
            case TenantStatusChanged e -> audit.record(e.tenantId(), actor, "tenant.status_changed", "tenant",
                    e.tenantId().toString(), Map.of("status", e.status()));
            case UserProvisioned e -> audit.record(e.tenantId(), actor, "user.provisioned", "user",
                    e.userId().toString(), Map.of("method", e.method()));
            case MembershipChanged e -> audit.record(e.tenantId(), actor, "membership.changed", "source",
                    e.source(), Map.of("users", e.affectedUsers().size(), "wholeTenant", e.wholeTenant()));
        }
    }

    @EventListener
    void on(SecurityEvent e) {
        try {
            audit.record(e.tenantId(), e.actor(), e.action(), e.subjectType(), e.subjectId(), e.details());
        } catch (RuntimeException ex) {
            log.warn("Couldn't write audit event {}: {}", e.action(), ex.getClass().getSimpleName());
        }
    }

    // the admin making the request, else the system (a sync)
    private static String actor() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        return auth == null || !auth.isAuthenticated() ? "system" : "admin:" + auth.getName();
    }
}
