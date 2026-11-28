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
 * </pre>
 *
 * Group expansion is deliberately not done here; ACLs store the group itself so membership
 * changes don't require rewriting every document.
 */
public record Principal(Kind kind, String tenant, String value) {

    public enum Kind {
        TENANT("t"), GROUP("g"), USER("u");

        final String prefix;

        Kind(String prefix) {
            this.prefix = prefix;
        }
    }

    private static final Pattern TENANT = Pattern.compile("[a-z0-9][a-z0-9-]{1,62}");
    private static final Pattern GROUP = Pattern.compile("[a-z0-9][a-z0-9._-]*");
    private static final Pattern EMAIL = Pattern.compile("[^@\\s:]+@[^@\\s:]+");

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
