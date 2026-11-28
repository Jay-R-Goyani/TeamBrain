package com.teambrain.identity;

import com.teambrain.identity.internal.IdentityRepository;
import java.util.Set;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Brings a tenant's users, groups and memberships in line with a snapshot. Safe to run
 * repeatedly: rows are matched by stable id/key, so nothing is duplicated, and memberships
 * that are no longer in the snapshot are removed.
 */
@Service
public class IdentityImport {

    private final Tenants tenants;
    private final IdentityRepository repository;
    private final ApplicationEventPublisher events;
    private final SourceIdentities sourceIdentities;

    IdentityImport(Tenants tenants, IdentityRepository repository, ApplicationEventPublisher events,
            SourceIdentities sourceIdentities) {
        this.tenants = tenants;
        this.repository = repository;
        this.events = events;
        this.sourceIdentities = sourceIdentities;
    }

    @Transactional
    public Result importSnapshot(String tenantSlug, String tenantName, IdentitySnapshot snapshot) {
        Tenant tenant = tenants.upsert(tenantSlug, tenantName);
        int users = repository.upsertUsers(tenant.id(), snapshot.users());
        int groups = repository.upsertGroups(tenant.id(), snapshot.groups());
        var memberships = repository.replaceMemberships(tenant.id(), snapshot.memberships());
        // imports are rare and can reshape the whole group tree: drop every cached principal set
        events.publishEvent(new MembershipChanged(tenant.id(), "teambrain", Set.of(), true));
        // emails or source ids may have changed: mappings that relied on them must follow
        sourceIdentities.remap(tenant.id());
        return new Result(tenant, users, groups, memberships.total(), memberships.added(), memberships.removed());
    }

    public record Result(Tenant tenant, int users, int groups, int memberships, int membershipsAdded,
            int membershipsRemoved) {
    }
}
