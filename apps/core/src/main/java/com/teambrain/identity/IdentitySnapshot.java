package com.teambrain.identity;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The full set of users, groups and memberships for one tenant, as provided by an identity
 * source (the Kayzen generator for now; an IdP or directory sync later).
 */
public record IdentitySnapshot(List<User> users, List<Group> groups, List<Membership> memberships) {

    /** {@code id} is stable across imports; {@code idpSubject} is the user's id at the IdP. */
    public record User(UUID id, String email, String displayName, String idpSubject, Map<String, Object> attributes) {
    }

    /** {@code parentKey} builds the group tree (null for top-level groups). */
    public record Group(UUID id, String key, String name, String parentKey, String externalId) {
    }

    /** Exactly one of {@code userEmail} / {@code memberGroupKey} is set. */
    public record Membership(String groupKey, String userEmail, String memberGroupKey) {

        public static Membership user(String groupKey, String email) {
            return new Membership(groupKey, email, null);
        }

        public static Membership group(String groupKey, String memberGroupKey) {
            return new Membership(groupKey, null, memberGroupKey);
        }
    }
}
