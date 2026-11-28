package com.teambrain.identity;

import java.util.List;
import java.util.Map;

// Users, groups and memberships read from a source. Each member list replaces the stored one.
public record SourceIdentityBatch(List<User> users, List<Group> groups, List<GroupMembers> members) {

    public SourceIdentityBatch {
        users = users == null ? List.of() : List.copyOf(users);
        groups = groups == null ? List.of() : List.copyOf(groups);
        members = members == null ? List.of() : List.copyOf(members);
    }

    // only verified emails are used to map to TeamBrain users
    public record User(String sourceId, String email, boolean emailVerified, String displayName, boolean active,
            Map<String, Object> attributes) {
    }

    public record Group(String sourceId, String name, Map<String, Object> attributes) {
    }

    public record Member(String kind, String sourceId) {

        public static Member user(String id) {
            return new Member("user", id);
        }

        public static Member group(String id) {
            return new Member("group", id);
        }
    }

    public record GroupMembers(String groupSourceId, List<Member> members) {

        public GroupMembers {
            members = List.copyOf(members);
        }
    }

    public boolean isEmpty() {
        return users.isEmpty() && groups.isEmpty() && members.isEmpty();
    }
}
