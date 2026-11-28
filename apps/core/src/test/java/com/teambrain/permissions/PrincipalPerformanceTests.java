package com.teambrain.permissions;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * principalsOf and visibleDocuments latency on a tenant shaped like a mid-size company: 2,000
 * users, 400 groups (tree + nested edges), 3 sources with 2,000 accounts and 300 groups each
 * (every account in ~10 groups), 20,000 documents. Data is bulk-inserted with SQL (this measures
 * reads). Targets: cached p95 &lt; 5 ms, uncached p95 &lt; 50 ms. Set TB_PERF_ENFORCE=false to
 * only report (e.g. on a noisy CI runner).
 */
@Tag("performance")
class PrincipalPerformanceTests extends PermissionTestSupport {

    static final Path REPORT = Path.of("build/reports/permission-performance.txt");

    UUID tenantId;
    List<UUID> userIds;

    void buildTenant() {
        String slug = "perf-" + UUID.randomUUID().toString().substring(0, 6);
        tenantId = jdbc.sql("INSERT INTO tenant (slug, name) VALUES (?, ?) RETURNING id").params(slug, slug)
                .query(UUID.class).single();
        jdbc.sql("SELECT setseed(0.42)").query().listOfRows();
        jdbc.sql("""
                INSERT INTO app_user (tenant_id, email, display_name)
                SELECT ?, 'user' || n || '@perf.test', 'User ' || n FROM generate_series(1, 2000) n""").param(tenantId).update();
        // 400 groups; group n's parent is a random earlier group (a tree ~6 levels deep)
        jdbc.sql("""
                INSERT INTO user_group (tenant_id, group_key, name)
                SELECT ?, 'g' || n, 'Group ' || n FROM generate_series(1, 400) n""").param(tenantId).update();
        jdbc.sql("""
                UPDATE user_group g SET parent_group_id = p.id FROM user_group p
                WHERE g.tenant_id = :t AND p.tenant_id = :t AND substr(g.group_key, 2)::int > 1
                  AND p.group_key = 'g' || (1 + floor(random() * (substr(g.group_key, 2)::int - 1)))::int""")
                .param("t", tenantId).update();
        // 200 nested edges between random groups (cycles allowed)
        jdbc.sql("""
                INSERT INTO group_member (tenant_id, group_id, member_group_id)
                SELECT DISTINCT ?::uuid, a.id, b.id FROM generate_series(1, 200) n
                JOIN user_group a ON a.tenant_id = ? AND a.group_key = 'g' || (1 + floor(random() * 400))::int
                JOIN user_group b ON b.tenant_id = ? AND b.group_key = 'g' || (1 + floor(random() * 400))::int
                WHERE a.id <> b.id ON CONFLICT DO NOTHING""").params(tenantId, tenantId, tenantId).update();
        // every user directly in 5 random groups
        jdbc.sql("""
                INSERT INTO group_member (tenant_id, group_id, member_user_id)
                SELECT DISTINCT ?::uuid, g.id, u.id FROM app_user u CROSS JOIN generate_series(1, 5) k
                JOIN user_group g ON g.tenant_id = ? AND g.group_key = 'g' || (1 + floor(random() * 400 + k * 0))::int
                WHERE u.tenant_id = ? ON CONFLICT DO NOTHING""").params(tenantId, tenantId, tenantId).update();
        for (String source : List.of("slack", "jira", "confluence")) {
            jdbc.sql("""
                    INSERT INTO source_identity (tenant_id, source, kind, source_id, email, email_verified, user_id,
                        mapping_method, status)
                    SELECT u.tenant_id, ?, 'user', 'U' || substr(u.email, 5, position('@' in u.email) - 5), u.email, true,
                        u.id, 'verified_email', 'active'
                    FROM app_user u WHERE u.tenant_id = ?""").params(source, tenantId).update();
            jdbc.sql("""
                    INSERT INTO source_identity (tenant_id, source, kind, source_id, status, members_synced)
                    SELECT ?, ?, 'group', 'G' || n, 'active', true FROM generate_series(1, 300) n""")
                    .params(tenantId, source).update();
            jdbc.sql("""
                    INSERT INTO source_membership (tenant_id, source, group_source_id, member_kind, member_source_id)
                    SELECT DISTINCT ?::uuid, ?, 'G' || (1 + floor(random() * 300 + k * 0))::int, 'user', 'U' || n
                    FROM generate_series(1, 2000) n CROSS JOIN generate_series(1, 10) k
                    ON CONFLICT DO NOTHING""").params(tenantId, source).update();
            jdbc.sql("""
                    INSERT INTO source_membership (tenant_id, source, group_source_id, member_kind, member_source_id)
                    SELECT DISTINCT ?::uuid, ?, 'G' || (1 + floor(random() * 300 + n * 0))::int, 'group',
                        'G' || (1 + floor(random() * 300))::int
                    FROM generate_series(1, 100) n ON CONFLICT DO NOTHING""").params(tenantId, source).update();
        }
        // 20,000 documents, 1-4 ACL entries each; ~3% tenant-wide
        jdbc.sql("""
                INSERT INTO document (tenant_id, source, external_id, source_version, content_hash, title, acl,
                    object_key, acl_observed_at)
                SELECT t.id, 'perf', 'd' || n, 1, 'h', 'Document ' || n,
                    (SELECT jsonb_agg(DISTINCT p) FROM (
                        SELECT CASE floor(random() * 33)::int
                            WHEN 0 THEN 't:' || t.slug || ':all'
                            ELSE (ARRAY['g:' || t.slug || ':g' || (1 + floor(random() * 400))::int,
                                        'u:' || t.slug || ':user' || (1 + floor(random() * 2000))::int || '@perf.test',
                                        'i:' || t.slug || ':slack:U' || (1 + floor(random() * 2000))::int,
                                        's:' || t.slug || ':jira:G' || (1 + floor(random() * 300))::int,
                                        's:' || t.slug || ':confluence:G' || (1 + floor(random() * 300))::int])
                                 [1 + floor(random() * 5)::int] END AS p
                        FROM generate_series(1, 1 + (n % 4)) WHERE n > 0) x),
                    'k', now()
                FROM tenant t CROSS JOIN generate_series(1, 20000) n WHERE t.id = ?""").param(tenantId).update();
        jdbc.sql("ANALYZE").update();
        userIds = new ArrayList<>(jdbc.sql("SELECT id FROM app_user WHERE tenant_id = ?").param(tenantId)
                .query(UUID.class).list());
        Collections.shuffle(userIds, new Random(42));
    }

    static List<Long> time(List<UUID> users, Consumer<UUID> call) {
        var micros = new ArrayList<Long>();
        for (UUID u : users) {
            long start = System.nanoTime();
            call.accept(u);
            micros.add((System.nanoTime() - start) / 1_000);
        }
        Collections.sort(micros);
        return micros;
    }

    static double ms(List<Long> sortedMicros, double p) {
        int i = (int) Math.ceil(p / 100 * sortedMicros.size()) - 1;
        return sortedMicros.get(Math.max(0, i)) / 1000.0;
    }

    static String line(String what, List<Long> micros) {
        return String.format(Locale.ROOT, "%-44s n=%d p50=%.2fms p95=%.2fms p99=%.2fms max=%.2fms%n", what,
                micros.size(), ms(micros, 50), ms(micros, 95), ms(micros, 99), ms(micros, 100));
    }

    @Test
    void principalsOfMeetsTheLatencyTargets() throws IOException {
        buildTenant();
        var warmup = userIds.subList(0, 300);
        var measured = userIds.subList(300, 1300);
        time(warmup, u -> principals.principalsOf(new UserRef(tenantId, u)));

        var uncached = time(measured, u -> principals.principalsOf(new UserRef(tenantId, u)));   // first call: miss
        var cached = time(measured, u -> principals.principalsOf(new UserRef(tenantId, u)));     // second: hit
        var databaseOnly = time(measured, u -> principals.compute(new UserRef(tenantId, u)));
        var visible = time(measured.subList(0, 500), u -> access.visibleDocuments(new UserRef(tenantId, u), null, 50));
        var visibleTitle = time(measured.subList(500, 1000),
                u -> access.visibleDocuments(new UserRef(tenantId, u), "Document 1", 50));

        double avgPrincipals = measured.stream().mapToInt(u -> principals.principalsOf(new UserRef(tenantId, u))
                .principals().size()).average().orElse(0);
        var sample = principals.principalsOf(new UserRef(tenantId, measured.getFirst())).principals();
        String plan = String.join("\n", jdbc.sql("""
                EXPLAIN (ANALYZE, COSTS OFF) SELECT id FROM document
                WHERE tenant_id = ? AND deleted_at IS NULL AND permission_state = 'complete' AND acl ??| CAST(? AS text[])
                ORDER BY title, id LIMIT 50""").params(tenantId, sample.toArray(String[]::new)).query(String.class).list());

        String report = "principalsOf / visibleDocuments on " + Runtime.getRuntime().availableProcessors()
                + " CPUs, " + System.getProperty("os.name") + " " + System.getProperty("os.arch")
                + ", Testcontainers PostgreSQL 17 + Redis 8 (local Docker)\n"
                + "data: 2000 users, 400 groups (tree + 200 nested edges), 3 sources x (2000 accounts, 300 groups, "
                + "~20000 memberships, 100 nested edges), 20000 documents; avg principals per user "
                + String.format(Locale.ROOT, "%.1f", avgPrincipals) + "\n"
                + line("principalsOf uncached (Redis miss + PostgreSQL)", uncached)
                + line("principalsOf cached (Redis hit)", cached)
                + line("compute only (PostgreSQL, no Redis)", databaseOnly)
                + line("visibleDocuments, no filter, limit 50", visible)
                + line("visibleDocuments, title filter, limit 50", visibleTitle)
                + "plan for one user's visibility query:\n" + plan + "\n";
        System.out.print(report);
        Files.createDirectories(REPORT.getParent());
        Files.writeString(REPORT, report);

        if (!"false".equals(System.getenv("TB_PERF_ENFORCE"))) {
            assertThat(ms(cached, 95)).as("cached p95 ms").isLessThan(5.0);
            assertThat(ms(uncached, 95)).as("uncached p95 ms").isLessThan(50.0);
        }
    }
}
