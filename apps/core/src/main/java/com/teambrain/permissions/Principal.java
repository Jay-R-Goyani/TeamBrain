package com.teambrain.permissions;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Someone (or a set of people) an ACL can grant access to. String form:
 *
 * <pre>
 *   t:&lt;tenant&gt;:all          everyone in the tenant
 *   g:&lt;tenant&gt;:&lt;group-key&gt;  members of a group, including members of its subgroups
 *   u:&lt;tenant&gt;:&lt;email&gt;      a single user, by (lower-case) email
 *   i:&lt;tenant&gt;:&lt;source&gt;:&lt;id&gt;  a user as a source knows them (e.g. a Slack or Atlassian account)
 *   s:&lt;tenant&gt;:&lt;source&gt;:&lt;id&gt;  a group as a source knows it (Google group, Confluence group,
 *                           Slack channel members, ...)
 * </pre>
 *
 * {@code i:} and {@code s:} principals refer to rows in {@code source_identity}; whether they
 * map to a TeamBrain user (and which groups contain whom) is resolved at read time, so an
 * identity mapping change never requires rewriting documents. Unresolvable ones grant nothing.
 *
 * Group expansion is deliberately not done here; ACLs store the group itself so membership
 * changes don't require rewriting every document.
 *
 * <p>The string form is the identity: two principals are the same exactly when their strings
 * are equal, so always go through {@link #normalize} (or the factories) before comparing.
 * The tenant is part of every principal, which is what keeps tenants apart in ACL matching.
 */
public record Principal(Kind kind, String tenant, String value) {

    public enum Kind {
        TENANT("t"), GROUP("g"), USER("u"), SOURCE_USER("i"), SOURCE_GROUP("s");

        final String prefix;

        Kind(String prefix) {
            this.prefix = prefix;
        }
    }

    private static final Pattern TENANT = Pattern.compile("[a-z0-9][a-z0-9-]{1,62}");
    private static final Pattern GROUP = Pattern.compile("[a-z0-9][a-z0-9._-]*");
    private static final Pattern EMAIL = Pattern.compile("[^@\\s:]+@[^@\\s:]+");
    // <source>:<id>; the id is whatever the source uses (case kept), no whitespace
    private static final Pattern SOURCE_REF = Pattern.compile("[a-z][a-z0-9-]*(?:\\.[a-z0-9][a-z0-9-]*)?:\\S+");

    public Principal {
        if (!TENANT.matcher(tenant).matches()) {
            throw new IllegalArgumentException("bad tenant in principal: " + tenant);
        }
        switch (kind) {
            case TENANT -> {
                if (!value.equals("all")) {
                    throw new IllegalArgumentException("tenant principal must be t:<tenant>:all");
                }
            }
            case GROUP -> {
                if (!GROUP.matcher(value).matches()) {
                    throw new IllegalArgumentException("bad group key in principal: " + value);
                }
            }
            case SOURCE_USER, SOURCE_GROUP -> {
                if (!SOURCE_REF.matcher(value).matches()) {
                    throw new IllegalArgumentException("source principal must be <source>:<id>: " + value);
                }
            }
            case USER -> {
                if (!EMAIL.matcher(value).matches() || !value.equals(value.toLowerCase(Locale.ROOT))) {
                    throw new IllegalArgumentException("user principal must be a lower-case email: " + value);
                }
            }
        }
    }

    public static Principal allOf(String tenant) {
        return new Principal(Kind.TENANT, tenant, "all");
    }

    public static Principal group(String tenant, String groupKey) {
        return new Principal(Kind.GROUP, tenant, groupKey);
    }

    public static Principal user(String tenant, String email) {
        return new Principal(Kind.USER, tenant, email.toLowerCase(Locale.ROOT));
    }

    public static Principal sourceUser(String tenant, String source, String id) {
        return new Principal(Kind.SOURCE_USER, tenant, source + ":" + id);
    }

    public static Principal sourceGroup(String tenant, String source, String id) {
        return new Principal(Kind.SOURCE_GROUP, tenant, source + ":" + id);
    }

    /** Canonical string form: trimmed, emails lower-cased. Throws if it isn't a valid principal. */
    public static String normalize(String s) {
        if (s == null) {
            throw new IllegalArgumentException("principal is null");
        }
        String trimmed = s.strip();
        if (trimmed.startsWith("u:")) {
            trimmed = trimmed.toLowerCase(Locale.ROOT);
        }
        return parse(trimmed).toString();
    }

    public static boolean isValid(String s) {
        try {
            normalize(s);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    public boolean belongsTo(String tenantSlug) {
        return tenant.equals(tenantSlug);
    }

    /** {@code g:} and {@code s:} principals: membership-derived. */
    public boolean isGroup() {
        return kind == Kind.GROUP || kind == Kind.SOURCE_GROUP;
    }

    public static Principal parse(String s) {
        String[] parts = s.split(":", 3);
        if (parts.length != 3) {
            throw new IllegalArgumentException("not a principal: " + s);
        }
        for (Kind k : Kind.values()) {
            if (k.prefix.equals(parts[0])) {
                return new Principal(k, parts[1], parts[2]);
            }
        }
        throw new IllegalArgumentException("unknown principal type in: " + s);
    }

    @Override
    public String toString() {
        return kind.prefix + ":" + tenant + ":" + value;
    }
}
