package com.teambrain.permissions;

import com.teambrain.IntegrationTest;
import com.teambrain.connectors.ConnectorTestSupport;
import com.teambrain.documents.DocumentAccess;
import com.teambrain.documents.Documents;
import com.teambrain.identity.IdentityImport;
import com.teambrain.identity.SourceIdentities;
import com.teambrain.identity.SourceIdentityBatch;
import com.teambrain.identity.Users;
import com.teambrain.permissions.PermissionFixtures.TestTenant;
import com.teambrain.permissions.PermissionOracle.Account;
import com.teambrain.permissions.PermissionOracle.Doc;
import com.teambrain.permissions.PermissionOracle.World;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.EdgeCasesMode;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.statistics.Statistics;
import net.jqwik.api.lifecycle.AfterContainer;
import net.jqwik.api.lifecycle.BeforeProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestContextManager;

/**
 * Randomized leak test. Each try builds two small tenants that deliberately share emails, group
 * keys and source ids, with nested (sometimes cyclic) groups, source accounts mapped by email in
 * every awkward way, and documents that are live, deleted, quarantined or stale. Then for every
 * user and every document it compares production (visibleDocuments + canRead, with the real
 * database, Redis cache and invalidation events) against {@link PermissionOracle}, before and
 * after a random list of changes. A grant the oracle doesn't make is a leak; a denial it doesn't
 * make is reported too.
 *
 * <p>{@code fixedSeed} always runs the same worlds (the CI gate, at least 10,000 checks);
 * {@code randomSeed} explores new ones on every run and jqwik prints the seed. To replay a failure,
 * put the printed seed into {@code @Property(seed = ...)}.
 */
@IntegrationTest
@Import(ConnectorTestSupport.class)
class PermissionLeakPropertyTests {

    static final AtomicLong CHECKS = new AtomicLong();
    static final AtomicLong LEAKS = new AtomicLong();
    static final AtomicLong WRONG_DENIALS = new AtomicLong();
    static final AtomicLong WORLDS = new AtomicLong();
    static final AtomicLong MUTATIONS = new AtomicLong();
    static final AtomicLong GRANTED = new AtomicLong();
    static final AtomicLong CYCLIC_WORLDS = new AtomicLong();
    static final long REQUIRED_CHECKS = 10_000;

    @Autowired
    JdbcClient jdbc;
    @Autowired
    IdentityImport identityImport;
    @Autowired
    SourceIdentities sourceIdentities;
    @Autowired
    Users users;
    @Autowired
    Documents documents;
    @Autowired
    DocumentAccess access;

    @BeforeProperty
    void injectSpring() throws Exception {
        new TestContextManager(getClass()).prepareTestInstance(this);
    }

    // --- generated world descriptions (plain data, so jqwik can shrink them) -----------------

    record GroupSpec(int parentPick, Set<Integer> users, Set<Integer> subgroups) {
    }

    /** emailForm: 0 exact, 1 upper case, 2 plus-alias, 3 unverified, 4 nobody's email. */
    record AccountSpec(int user, int emailForm, boolean active) {
    }

    record SourceGroupSpec(Set<Integer> accounts, Set<Integer> subgroups) {
    }

    /** state: 0-3 live, 4 deleted, 5 quarantined, 6 permissions too old to trust. */
    record DocSpec(boolean everyone, Set<Integer> users, Set<Integer> groups, Set<Integer> accounts,
            Set<Integer> sourceGroups, boolean unknown, int state) {
    }

    record TenantSpec(List<Boolean> disabled, List<GroupSpec> groups, List<AccountSpec> accounts,
            List<SourceGroupSpec> sourceGroups, List<DocSpec> docs) {
    }

    record Mutation(int kind, int a, int b) {
    }

    record WorldSpec(TenantSpec first, TenantSpec second, List<Mutation> mutations) {
    }

    @Provide
    Arbitrary<WorldSpec> worlds() {
        return Combinators.combine(tenant(), tenant(), mutation().list().ofMaxSize(6)).as(WorldSpec::new);
    }

    static Arbitrary<Set<Integer>> picks() {
        return Arbitraries.integers().between(0, 9).set().ofMaxSize(3);
    }

    static Arbitrary<TenantSpec> tenant() {
        var disabled = Arbitraries.integers().between(0, 4).map(i -> i == 0).list().ofMinSize(1).ofMaxSize(6);
        var groups = Combinators.combine(Arbitraries.integers().between(0, 9), picks(), picks()).as(GroupSpec::new)
                .list().ofMaxSize(5);
        var accounts = Combinators.combine(Arbitraries.integers().between(0, 9), Arbitraries.integers().between(0, 4),
                Arbitraries.integers().between(0, 5).map(i -> i != 0)).as(AccountSpec::new).list().ofMaxSize(5);
        var sourceGroups = Combinators.combine(picks(), picks()).as(SourceGroupSpec::new).list().ofMaxSize(4);
        var docs = Combinators.combine(Arbitraries.integers().between(0, 3).map(i -> i == 0), picks(), picks(), picks(),
                picks(), Arbitraries.integers().between(0, 5).map(i -> i == 0), Arbitraries.integers().between(0, 6))
                .as(DocSpec::new).list().ofMinSize(1).ofMaxSize(10);
        return Combinators.combine(disabled, groups, accounts, sourceGroups, docs).as(TenantSpec::new);
    }

    static Arbitrary<Mutation> mutation() {
        return Combinators.combine(Arbitraries.integers().between(0, 8), Arbitraries.integers().between(0, 9),
                Arbitraries.integers().between(0, 9)).as(Mutation::new);
    }

    @Property(tries = 100, seed = "20261128", edgeCases = EdgeCasesMode.NONE)
    boolean productionNeverGrantsWhatTheOracleDenies_fixedSeed(@ForAll("worlds") WorldSpec spec) {
        return check(spec);
    }

    @Property(tries = 15, edgeCases = EdgeCasesMode.NONE)
    boolean productionNeverGrantsWhatTheOracleDenies_randomSeed(@ForAll("worlds") WorldSpec spec) {
        return check(spec);
    }

    @AfterContainer
    static void requireEnoughChecksAndNoLeaks() throws IOException {
        String summary = String.format(Locale.ROOT,
                "worlds=%d (with group cycles: %d) mutations=%d checks=%d (granted by the oracle: %d) leaks=%d wrong_denials=%d%n",
                WORLDS.get(), CYCLIC_WORLDS.get(), MUTATIONS.get(), CHECKS.get(), GRANTED.get(), LEAKS.get(),
                WRONG_DENIALS.get());
        System.out.print("Permission leak suite: " + summary);
        Path out = Path.of("build/reports/permission-leak-summary.txt");
        Files.createDirectories(out.getParent());
        Files.writeString(out, summary);
        if (LEAKS.get() > 0 || WRONG_DENIALS.get() > 0) {
            throw new AssertionError("permission mismatches: " + summary);
        }
        if (CHECKS.get() < REQUIRED_CHECKS) {
            throw new AssertionError("only " + CHECKS.get() + " checks ran, need " + REQUIRED_CHECKS);
        }
    }

    // --- one try -------------------------------------------------------------------------------

    private boolean check(WorldSpec spec) {
        WORLDS.incrementAndGet();
        var fixtures = new PermissionFixtures(jdbc, identityImport, sourceIdentities, users, documents);
        var worlds = List.of(build(fixtures.tenant("lk"), spec.first()), build(fixtures.tenant("lk"), spec.second()));
        plantForeignAcl(worlds.get(0), worlds.get(1));
        plantForeignAcl(worlds.get(1), worlds.get(0));
        if (worlds.stream().anyMatch(PermissionLeakPropertyTests::hasCycle)) {
            CYCLIC_WORLDS.incrementAndGet();
        }
        Statistics.label("docs per tenant").collect(spec.first().docs().size() > 5 ? "6-10" : "1-5");
        Statistics.label("groups").collect(spec.first().groups().size() + spec.second().groups().size() > 4 ? "5+" : "0-4");
        Statistics.label("mutations").collect(spec.mutations().size());
        compare(worlds, "initial");
        for (Mutation m : spec.mutations()) {
            apply(worlds.get((m.a() + m.b() + m.kind()) % 2), m);
            MUTATIONS.incrementAndGet();
        }
        compare(worlds, "after " + spec.mutations());
        return true;
    }

    private World build(TestTenant t, TenantSpec spec) {
        var w = new World(t);
        int userCount = spec.disabled().size();
        for (int i = 0; i < userCount; i++) {
            w.users.add(t.user("u" + i));
            w.disabled.add(spec.disabled().get(i));
        }
        for (int g = 0; g < spec.groups().size(); g++) {
            var gs = spec.groups().get(g);
            int parent = gs.parentPick() % (g + 1);  // only earlier groups: the tree has no cycles
            w.parent.add(parent == g ? null : parent);
            w.groupUsers.add(new HashSet<>(mod(gs.users(), userCount)));
            w.subgroups.add(new HashSet<>());
            t.group("g" + g, parent == g ? null : "g" + parent);
        }
        for (int g = 0; g < spec.groups().size(); g++) {
            // nested groups may point anywhere, including back up: cycles are allowed
            for (int child : mod(spec.groups().get(g).subgroups(), spec.groups().size())) {
                if (child != g) {
                    w.subgroups.get(g).add(child);
                }
            }
        }
        importTeamBrainGroups(w);
        for (int i = 0; i < userCount; i++) {
            if (w.disabled.get(i)) {
                users.setStatus(t.id, w.users.get(i), "disabled");
            }
        }

        var batchUsers = new ArrayList<SourceIdentityBatch.User>();
        for (int a = 0; a < spec.accounts().size(); a++) {
            var as = spec.accounts().get(a);
            var acc = new Account("A" + a, as.user() % userCount, as.emailForm(), as.active());
            w.accounts.add(acc);
            batchUsers.add(sourceUser(acc));
        }
        var batchGroups = new ArrayList<SourceIdentityBatch.GroupMembers>();
        for (int g = 0; g < spec.sourceGroups().size(); g++) {
            var sg = spec.sourceGroups().get(g);
            w.sourceGroupAccounts.add(new HashSet<>(mod(sg.accounts(), w.accounts.size())));
            var nested = new HashSet<Integer>();
            for (int child : mod(sg.subgroups(), spec.sourceGroups().size())) {
                if (child != g) {
                    nested.add(child);
                }
            }
            w.sourceGroupChildren.add(nested);
        }
        for (int g = 0; g < spec.sourceGroups().size(); g++) {
            batchGroups.add(groupMembers(w, g));
        }
        t.source("src", new SourceIdentityBatch(batchUsers, List.of(), batchGroups));
        w.mapAccounts(w.accounts);

        for (int d = 0; d < spec.docs().size(); d++) {
            var ds = spec.docs().get(d);
            var doc = new Doc("d" + d);
            doc.acl.addAll(acl(w, ds.everyone(), ds.users(), ds.groups(), ds.accounts(), ds.sourceGroups(), ds.unknown()));
            switch (ds.state()) {
                case 5 -> {
                    doc.quarantined = true;
                    doc.id = t.quarantined(doc.externalId);
                    doc.acl.clear();
                }
                default -> doc.id = t.doc(doc.externalId, doc.acl.toArray(String[]::new));
            }
            if (ds.state() == 4) {
                t.delete(doc.externalId);
                doc.deleted = true;
            }
            if (ds.state() == 6) {
                t.age(doc.externalId, Duration.ofMinutes(30));
                doc.stale = true;
            }
            w.docs.add(doc);
        }
        return w;
    }

    /**
     * A row no write path can produce: a document of {@code owner} whose ACL names the other
     * tenant's principals (as a bug or manual edit might leave). Nobody may see it.
     */
    private void plantForeignAcl(World owner, World other) {
        var o = other.tenant;
        String acl = "[\"" + o.all() + "\", \"" + o.g("g0") + "\", \"" + o.u("u0") + "\", \"" + o.i("src", "A0") + "\"]";
        var doc = new Doc("foreign");
        doc.foreign = true;
        doc.acl.addAll(List.of(o.all(), o.g("g0"), o.u("u0"), o.i("src", "A0")));
        doc.id = jdbc.sql("""
                INSERT INTO document (tenant_id, source, external_id, source_version, acl, object_key, content_hash,
                    title, acl_observed_at)
                VALUES (?, 'test', 'foreign', 1, ?::jsonb, 'k', 'h', 'Foreign', now()) RETURNING id""")
                .params(owner.tenant.id, acl).query(UUID.class).single();
        owner.docs.add(doc);
    }

    private List<String> acl(World w, boolean everyone, Set<Integer> userPicks, Set<Integer> groupPicks,
            Set<Integer> accountPicks, Set<Integer> sourceGroupPicks, boolean unknown) {
        var t = w.tenant;
        var acl = new ArrayList<String>();
        if (everyone) {
            acl.add(t.all());
        }
        mod(userPicks, w.users.size()).forEach(u -> acl.add(t.u("u" + u)));
        mod(groupPicks, w.parent.size()).forEach(g -> acl.add(t.g("g" + g)));
        mod(accountPicks, w.accounts.size()).forEach(a -> acl.add(t.i("src", "A" + a)));
        mod(sourceGroupPicks, w.sourceGroupAccounts.size()).forEach(g -> acl.add(t.s("src", "G" + g)));
        if (unknown) {
            acl.add(t.g("no-such-group"));
            acl.add(t.i("src", "NOBODY"));
            // near misses: one character longer than principals that do exist
            acl.add(t.g("g0x"));
            acl.add(t.u("u0x"));
            acl.add(t.i("src", "A0x"));
        }
        return acl;
    }

    private void apply(World w, Mutation m) {
        var t = w.tenant;
        int userCount = w.users.size();
        switch (m.kind()) {
            case 0 -> {  // toggle a user's membership in a TeamBrain group
                if (w.parent.isEmpty()) {
                    return;
                }
                var members = w.groupUsers.get(m.b() % w.parent.size());
                int u = m.a() % userCount;
                if (!members.remove(u)) {
                    members.add(u);
                }
                importTeamBrainGroups(w);
            }
            case 1 -> {  // toggle a nested-group edge (may create or break a cycle)
                if (w.parent.size() < 2) {
                    return;
                }
                int parent = m.a() % w.parent.size();
                int child = m.b() % w.parent.size();
                if (parent == child) {
                    return;
                }
                if (!w.subgroups.get(parent).remove(child)) {
                    w.subgroups.get(parent).add(child);
                }
                importTeamBrainGroups(w);
            }
            case 2 -> {  // disable / re-enable
                int u = m.a() % userCount;
                boolean disable = !w.disabled.get(u);
                users.setStatus(t.id, w.users.get(u), disable ? "disabled" : "active");
                w.disabled.set(u, disable);
            }
            case 3 -> {  // admin unlinks an account
                if (w.accounts.isEmpty()) {
                    return;
                }
                var acc = w.accounts.get(m.a() % w.accounts.size());
                sourceIdentities.setMapping(t.sourceIdentityId("src", acc.id), null);
                acc.mappedUser = null;
                acc.locked = true;
            }
            case 4 -> {  // admin maps an account to someone else
                if (w.accounts.isEmpty()) {
                    return;
                }
                var acc = w.accounts.get(m.a() % w.accounts.size());
                int target = m.b() % userCount;
                if (w.accounts.stream().anyMatch(o -> o != acc && o.locked && Integer.valueOf(target).equals(o.mappedUser))) {
                    return;  // refused by design: another account is mapped to them by hand
                }
                sourceIdentities.setMapping(t.sourceIdentityId("src", acc.id), w.users.get(target));
                for (var other : w.accounts) {
                    if (other != acc && !other.locked && Integer.valueOf(target).equals(other.mappedUser)) {
                        other.mappedUser = null;
                    }
                }
                acc.mappedUser = target;
                acc.locked = true;
            }
            case 5 -> {  // the source changes a document's ACL (new version)
                var doc = w.docs.get(m.a() % w.docs.size());
                if (doc.deleted || doc.quarantined || doc.foreign) {
                    return;
                }
                var acl = acl(w, m.b() % 4 == 0, Set.of(m.b()), Set.of(m.a()), Set.of(m.b() + 1), Set.of(m.a() + m.b()),
                        false);
                t.doc(doc.externalId, acl.toArray(String[]::new));
                doc.acl.clear();
                doc.acl.addAll(acl);
                doc.stale = false;
            }
            case 6 -> {  // deleted at the source
                var doc = w.docs.get(m.a() % w.docs.size());
                if (doc.foreign) {
                    return;
                }
                t.delete(doc.externalId);
                doc.deleted = true;
            }
            case 7 -> {  // an account joins or leaves a source group
                if (w.sourceGroupAccounts.isEmpty() || w.accounts.isEmpty()) {
                    return;
                }
                int g = m.b() % w.sourceGroupAccounts.size();
                int a = m.a() % w.accounts.size();
                if (!w.sourceGroupAccounts.get(g).remove(a)) {
                    w.sourceGroupAccounts.get(g).add(a);
                }
                t.source("src", new SourceIdentityBatch(List.of(), List.of(), List.of(groupMembers(w, g))));
            }
            default -> {  // an account is deactivated or comes back
                if (w.accounts.isEmpty()) {
                    return;
                }
                var acc = w.accounts.get(m.a() % w.accounts.size());
                acc.active = !acc.active;
                t.source("src", new SourceIdentityBatch(List.of(sourceUser(acc)), List.of(), List.of()));
                w.mapAccounts(List.of(acc));
            }
        }
    }

    private void importTeamBrainGroups(World w) {
        var t = w.tenant;
        t.memberships.clear();
        for (int g = 0; g < w.parent.size(); g++) {
            for (int u : w.groupUsers.get(g)) {
                t.member("g" + g, "u" + u);
            }
            for (int child : w.subgroups.get(g)) {
                t.subgroup("g" + g, "g" + child);
            }
        }
        t.sync();
    }

    private SourceIdentityBatch.User sourceUser(Account acc) {
        String email = switch (acc.emailForm) {
            case 0, 3 -> "u" + acc.userPick + "@x.test";
            case 1 -> ("U" + acc.userPick + "@X.TEST");
            case 2 -> "u" + acc.userPick + "+alias@x.test";
            default -> "nobody-" + acc.id + "@x.test";
        };
        return new SourceIdentityBatch.User(acc.id, email, acc.emailForm != 3, acc.id, acc.active, Map.of());
    }

    private static SourceIdentityBatch.GroupMembers groupMembers(World w, int g) {
        var members = new ArrayList<SourceIdentityBatch.Member>();
        w.sourceGroupAccounts.get(g).forEach(a -> members.add(SourceIdentityBatch.Member.user("A" + a)));
        w.sourceGroupChildren.get(g).forEach(c -> members.add(SourceIdentityBatch.Member.group("G" + c)));
        return new SourceIdentityBatch.GroupMembers("G" + g, members);
    }

    private static boolean hasCycle(World w) {
        for (int start = 0; start < w.subgroups.size(); start++) {
            var seen = new HashSet<Integer>();
            var todo = new ArrayList<>(w.subgroups.get(start));
            while (!todo.isEmpty()) {
                int g = todo.removeLast();
                if (g == start) {
                    return true;
                }
                if (seen.add(g)) {
                    todo.addAll(w.subgroups.get(g));
                }
            }
        }
        return false;
    }

    private static List<Integer> mod(Set<Integer> picks, int size) {
        return size == 0 ? List.of() : picks.stream().map(p -> p % size).distinct().sorted().toList();
    }

    // --- production vs oracle ------------------------------------------------------------------

    private void compare(List<World> worlds, String stage) {
        var problems = new ArrayList<String>();
        for (World userWorld : worlds) {
            for (int u = 0; u < userWorld.users.size(); u++) {
                var ref = new UserRef(userWorld.tenant.id, userWorld.users.get(u));
                var visible = new HashSet<UUID>();
                access.visibleDocuments(ref, null, 200).forEach(d -> visible.add(d.id()));
                for (World docWorld : worlds) {
                    for (Doc doc : docWorld.docs) {
                        boolean expectVisible = PermissionOracle.visible(userWorld, u, docWorld, doc);
                        boolean expectRead = PermissionOracle.canRead(userWorld, u, docWorld, doc);
                        boolean read = access.canRead(ref, doc.id).allowed();
                        record(problems, expectVisible, visible.contains(doc.id), "visible", userWorld, u, docWorld, doc);
                        record(problems, expectRead, read, "canRead", userWorld, u, docWorld, doc);
                        CHECKS.incrementAndGet();
                        if (expectRead) {
                            GRANTED.incrementAndGet();
                        }
                    }
                }
                // the same user id looked up under the other tenant is nobody
                for (World other : worlds) {
                    if (other != userWorld) {
                        var crossed = new UserRef(other.tenant.id, userWorld.users.get(u));
                        if (!access.visibleDocuments(crossed, null, 200).isEmpty()
                                || other.docs.stream().anyMatch(d -> access.canRead(crossed, d.id).allowed())) {
                            LEAKS.incrementAndGet();
                            problems.add("LEAK cross-tenant user ref " + crossed);
                        }
                    }
                }
            }
        }
        if (!problems.isEmpty()) {
            throw new AssertionError(stage + ":\n  " + String.join("\n  ", problems));
        }
    }

    private static void record(List<String> problems, boolean expected, boolean actual, String check, World userWorld,
            int u, World docWorld, Doc doc) {
        if (expected == actual) {
            return;
        }
        if (actual) {
            LEAKS.incrementAndGet();
        } else {
            WRONG_DENIALS.incrementAndGet();
        }
        problems.add((actual ? "LEAK " : "WRONG DENIAL ") + check + " user=u" + u + "@" + userWorld.tenant.slug
                + " doc=" + doc.externalId + "@" + docWorld.tenant.slug + " acl=" + doc.acl
                + " deleted=" + doc.deleted + " quarantined=" + doc.quarantined + " stale=" + doc.stale
                + " oracle principals=" + PermissionOracle.principals(userWorld, u));
    }
}
