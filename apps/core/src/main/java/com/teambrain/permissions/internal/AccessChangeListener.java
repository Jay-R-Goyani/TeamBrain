package com.teambrain.permissions.internal;

import com.teambrain.identity.AccessChange;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

/*
 * Drops cached principal sets right after an identity change commits, in the committing thread.
 * Idempotent (deleting and bumping a generation twice is harmless) and order-independent (a
 * generation only ever goes up). If Redis is down, PrincipalCache retries and stops trusting
 * its entries for that tenant meanwhile.
 */
@Component
class AccessChangeListener {

    private static final Logger log = LoggerFactory.getLogger("teambrain.security");

    private final PrincipalCache cache;

    AccessChangeListener(PrincipalCache cache) {
        this.cache = cache;
    }

    @TransactionalEventListener(fallbackExecution = true)
    void on(AccessChange change) {
        if (change.wholeTenant()) {
            cache.invalidateTenant(change.tenantId());
        } else {
            cache.invalidateUsers(change.tenantId(), change.affectedUsers());
        }
        log.info("principals invalidated change={} tenant={} users={}", change.getClass().getSimpleName(),
                change.tenantId(), change.wholeTenant() ? "all" : change.affectedUsers().size());
    }
}
