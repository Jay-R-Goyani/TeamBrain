package com.teambrain.permissions;

import com.teambrain.permissions.PermissionFixtures.TestTenant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * The expected answer, worked out the slow, obvious way from the test's own model of the world.
 * Deliberately shares nothing with production: no SQL, no cache, no Principal parsing, no
 * recursive queries; groups are expanded by looping until nothing changes.
 */
final class PermissionOracle {

    private PermissionOracle() {
    }

    static final class Account {
        final String id;
        final int userPick;
        final int emailForm;
        boolean active;
        Integer mappedUser;
        boolean locked;

        Account(String id, int userPick, int emailForm, boolean active) {
            this.id = id;
            this.userPick = userPick;
            this.emailForm = emailForm;
            this.active = active;
        }
    }

    static final class Doc {
        final String externalId;
        UUID id;
        final List<String> acl = new ArrayList<>();
        boolean deleted;
        boolean quarantined;
        boolean stale;
        boolean foreign;

        Doc(String externalId) {
            this.externalId = externalId;
        }
    }

    static final class World {
        final TestTenant tenant;
        final List<UUID> users = new ArrayList<>();
        final List<Boolean> disabled = new ArrayList<>();
        final List<Integer> parent = new ArrayList<>();
        final List<Set<Integer>> groupUsers = new ArrayList<>();
        final List<Set<Integer>> subgroups = new ArrayList<>();
        final List<Account> accounts = new ArrayList<>();
        final List<Set<Integer>> sourceGroupAccounts = new ArrayList<>();
        final List<Set<Integer>> sourceGroupChildren = new ArrayList<>();
        final List<Doc> docs = new ArrayList<>();

        World(TestTenant tenant) {
            this.tenant = tenant;
        }

        /**
         * The documented mapping rule: only a verified email equal (ignoring case) to a user's
         * email; never an alias; never when another account of the source has the same verified
         * email (ambiguous: nobody gets it); never a user an admin gave another account; never
         * touch a mapping an admin set.
         */
        void mapAccounts(List<Account> batch) {
            for (Account acc : batch) {
                if (acc.locked) {
                    continue;
                }
                Integer candidate = verifiedMatch(acc) ? acc.userPick : null;
                for (Account other : accounts) {
                    if (other == acc || candidate == null) {
                        continue;
                    }
                    if (verifiedMatch(other) && other.userPick == acc.userPick) {
                        candidate = null;                  // ambiguous
                    } else if (other.locked && candidate.equals(other.mappedUser)) {
                        candidate = null;                  // an admin gave this user another account
                    }
                }
                acc.mappedUser = candidate;
            }
        }

        static boolean verifiedMatch(Account a) {
            return a.emailForm == 0 || a.emailForm == 1;
        }
    }

    static Set<String> principals(World w, int user) {
        String t = w.tenant.slug;
        var out = new HashSet<String>();
        out.add("t:" + t + ":all");
        out.add("u:" + t + ":u" + user + "@x.test");

        var groups = new HashSet<Integer>();
        for (int g = 0; g < w.groupUsers.size(); g++) {
            if (w.groupUsers.get(g).contains(user)) {
                groups.add(g);
            }
        }
        boolean grew = true;
        while (grew) {
            grew = false;
            for (int g : new ArrayList<>(groups)) {
                Integer p = w.parent.get(g);
                if (p != null) {
                    grew |= groups.add(p);
                }
                for (int h = 0; h < w.subgroups.size(); h++) {
                    if (w.subgroups.get(h).contains(g)) {
                        grew |= groups.add(h);
                    }
                }
            }
        }
        groups.forEach(g -> out.add("g:" + t + ":g" + g));

        var accounts = new HashSet<Integer>();
        for (int a = 0; a < w.accounts.size(); a++) {
            Account acc = w.accounts.get(a);
            if (acc.active && Integer.valueOf(user).equals(acc.mappedUser)) {
                accounts.add(a);
                out.add("i:" + t + ":src:" + acc.id);
            }
        }
        var sourceGroups = new HashSet<Integer>();
        for (int g = 0; g < w.sourceGroupAccounts.size(); g++) {
            for (int a : w.sourceGroupAccounts.get(g)) {
                if (accounts.contains(a)) {
                    sourceGroups.add(g);
                }
            }
        }
        grew = true;
        while (grew) {
            grew = false;
            for (int h = 0; h < w.sourceGroupChildren.size(); h++) {
                for (int child : w.sourceGroupChildren.get(h)) {
                    if (sourceGroups.contains(child)) {
                        grew |= sourceGroups.add(h);
                    }
                }
            }
        }
        sourceGroups.forEach(g -> out.add("s:" + t + ":src:G" + g));
        return out;
    }

    /** Early filter: right tenant, active user, live complete document, any ACL entry matches. */
    static boolean visible(World userWorld, int user, World docWorld, Doc doc) {
        if (userWorld != docWorld || userWorld.disabled.get(user) || doc.deleted || doc.quarantined || doc.foreign) {
            return false;
        }
        var mine = principals(userWorld, user);
        for (String entry : doc.acl) {
            if (mine.contains(entry)) {
                return true;
            }
        }
        return false;
    }

    /** Late check: as visible, and the permissions are recent enough (no source to ask here). */
    static boolean canRead(World userWorld, int user, World docWorld, Doc doc) {
        return visible(userWorld, user, docWorld, doc) && !doc.stale;
    }
}
