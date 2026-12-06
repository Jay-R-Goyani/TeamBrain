# Security testing guide

## Commands

| Command | What runs | Time |
|---------|-----------|------|
| `make permissions-test` | every permission test: unit, targeted integration, cache, connectors' source checks, Kayzen oracle, leak suite | ~1–2 min |
| `make permissions-leak-test` | only the randomized leak suite (`PermissionLeakPropertyTests`) | ~40 s |
| `make permissions-performance-test` | `principalsOf` latency (tag `performance`, not part of `make test`) | ~1 min |
| `make app-test` / `make test` | everything (includes the leak suite and the Kayzen oracle) | |

All of them need Docker (Testcontainers: PostgreSQL, Kafka, SeaweedFS, Redis). None need source
credentials.

## The test suites

| Suite | Checks |
|-------|--------|
| `PrincipalTests`, `AclTests` | principal syntax, normalization, tenant in every principal, malformed input |
| `AccessPolicyTests` | each rule and reason, staleness, a source answer can't widen access |
| `PrincipalResolutionTests` | direct / nested / tree groups, 3-level nesting, cycles, removal, source groups, deleted groups, inactive accounts, tenants, sorted + immutable |
| `IdentityAccessTests` | verified email, case, aliases, unverified, missing, duplicate, unlink, reassignment, deactivation, tenant mismatch, audit |
| `PrincipalCacheTests` | hit, miss, expiry, invalidation (group, source membership), no reuse across users/tenants, the compute/invalidate race, Redis down |
| `DocumentAccessTests` | early filter vs late check, deleted, quarantined, title filter escaping, ACL update/revocation, corrupt ACL, disabled/unknown users, cross-tenant (audited), source check: fresh, confirmed, revoked, wider answer, deleted, incomplete, timeout, failure, unsupported, disabled connector |
| `SourcePermissionCheckTests` | the real Drive and Slack connectors' `currentPermissions` against the fake APIs; private channel membership |
| `RevocationFreshnessTests` | measured revocation latency (Drive share removal, Slack channel removal, stale late check) |
| `KayzenTruthOracleTests` | every Kayzen user × every Kayzen document vs the generator's `truth.json` |
| `PermissionLeakPropertyTests` | randomized worlds vs `PermissionOracle` |
| `PermissionAdminApiTests` | debug endpoints need the admin role, never return content |
| `GraphTests`, `GraphApiTests`, `KayzenGraphTruthTests` | a restricted project doesn't exist for non-readers (search, details, experts, chat), revocation hides facts at once, other tenants' entity ids are 404, exploration shows only edges with readable evidence |
| `AgentTests` | the agent never cites or summarizes the HR-only hiring plan for an engineer (and does for HR); another tenant's run sees nothing; document instructions never propose actions or leak salary bands; tasks are per owner |
| `ActionTests`, `AgentApiTests` | approval needs the requester (or their workspace admin) and the exact payload hash; edits invalidate; six concurrent approvals execute once; rejected/cancelled/expired can't be approved; another tenant's admin sees nothing; the audit trail is tenant-scoped |

## The oracle

`PermissionOracle` (test code) decides access from the test's own in-memory model: lists of
users, groups, parent links, nested-group edges, accounts, source groups, documents. It expands
groups by looping until nothing changes, applies the mapping rule (verified email equal ignoring
case, no aliases, first account wins, admin mappings are final), and matches ACL strings. It
doesn't use SQL, the cache, `Principal`, `AccessPolicy` or any production class, so a bug in
production logic can't be mirrored in the oracle.

`KayzenTruthOracleTests` uses a second, independent oracle: `truth.json`, written by the Python
generator, which lists the readers of every object.

## The randomized leak suite

`PermissionLeakPropertyTests` (jqwik). Each try generates two tenants that intentionally reuse
the same emails (`u0@x.test`), group keys (`g0`) and source ids (`A0`, `G0`), with:

- 1–6 users (≈20% disabled), 0–5 groups with a random tree and random nested-group edges
  (cycles happen in about half the worlds), 0–5 source accounts whose email is exact, upper-case,
  a `+alias`, unverified, or nobody's, some deactivated, 0–4 source groups with nesting;
- 1–10 documents per tenant with random ACLs (tenant, users, groups, accounts, source groups,
  unknown principals), some deleted, quarantined, or with permissions too old to trust;
- 0–6 random changes: membership and nesting toggles, disable/enable, admin unlink and
  reassignment, ACL changes, deletions, source-group changes, account deactivation.

All of it goes through production services, so events, cache invalidation and the real database are
exercised. Before and after the changes, **every user × every document of both tenants** is
compared on `visibleDocuments` and `canRead`, plus every user id looked up under the other tenant.

- A grant the oracle doesn't make: **leak**. A denial it doesn't make: **wrong denial**. Either
  fails the test, with the whole mismatch listed (user, document, ACL, the oracle's principals).
- jqwik then shrinks the generated world to a minimal failing one and prints it.
- After the class, the suite fails unless it ran at least **10,000** checks with zero mismatches,
  and writes `apps/core/build/reports/permission-leak-summary.txt`.

### Seeds and reproducing a failure

- `productionNeverGrantsWhatTheOracleDenies_fixedSeed`: seed `20261128`, 100 worlds. Same worlds on
  every run: the CI gate.
- `productionNeverGrantsWhatTheOracleDenies_randomSeed`: a new seed every run (15 worlds), printed in
  the report as `seed = …`.

To reproduce, copy the printed seed into the property, e.g. `@Property(tries = 15, seed = "-24420253…")`,
and run `make permissions-leak-test`. jqwik also re-runs the last failing sample first by default
(`.jqwik-database`). When a failure is fixed, add a targeted test for the minimal example.

## Interpreting results

```
Permission leak suite: worlds=115 (with group cycles: 61) mutations=334 checks=16182 (granted by the oracle: 2407) leaks=0 wrong_denials=0
```

- `checks` must be ≥ 10,000; `granted` should be a meaningful share (if it's near 0, the generator
  has drifted towards worlds where nobody can read anything, and the test proves little).
- jqwik's statistics in the test output show the spread of world sizes and change counts.
- `leaks > 0` is a security bug: stop and fix. `wrong_denials > 0` is a correctness bug (or the
  oracle's model of a rule is outdated: check the rule's documentation first).

## Proving the tests can fail

The suites were checked by injecting bugs into production code (mutation testing); the list of
injected bugs and the result are in [measured results](../results.md#permissions-can-a-user-ever-see-a-document-they-shouldnt).
Repeat this after big changes: break a rule, run `make permissions-test`, expect a failure.

## Freshness and performance tests

`RevocationFreshnessTests` prints per-scenario latencies (n, p50, p95, max) for revocations against
the fake APIs. `PrincipalPerformanceTests` prints p50/p95/max for cached and uncached
`principalsOf` on a generated tenant (2,000 users, 400 nested groups, 3 sources). Both print to the
test output and `build/reports/`. Neither is a live-system measurement.

## Live permission tests

`make test-live-connectors` (opt-in, `TB_LIVE_*` variables, see [connectors](../connectors/README.md))
runs read-only checks against real accounts. CI never runs them.
