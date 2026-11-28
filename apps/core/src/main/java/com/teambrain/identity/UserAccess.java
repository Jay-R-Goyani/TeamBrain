package com.teambrain.identity;

import java.util.List;
import java.util.UUID;

/**
 * Raw facts the permissions module turns into a principal set: the user, their tenant, every
 * TeamBrain group they're in (nested groups and the group tree included), their active source
 * accounts and every source group those accounts are in (nested included).
 */
public record UserAccess(UUID tenantId, String tenantSlug, boolean tenantActive, UUID userId, String email,
        boolean userActive, List<String> groupKeys, List<SourceRef> sourceAccounts, List<SourceRef> sourceGroups) {

    public record SourceRef(String source, String id) {
    }

    public UserAccess {
        groupKeys = List.copyOf(groupKeys);
        sourceAccounts = List.copyOf(sourceAccounts);
        sourceGroups = List.copyOf(sourceGroups);
    }
}
