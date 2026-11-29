# ADR 0006: Knowledge graph in PostgreSQL tables

- **Status:** Accepted
- **Date:** 2026-11-29
- **Milestone:** M5

## Context

M5 adds a company knowledge graph (people, teams, projects, services, technologies, topics,
decisions and their relationships) and an Expert Finder on top of it. Every relationship needs
evidence, and nothing may be shown unless the asker can read that evidence, under the same
permission rules as search (M3).

The queries M5 needs are shallow and anchored:
- one entity and its neighbours;
- the people connected to one technology, project or topic;
- projects sharing technologies, people or teams (two hops, from one project).

The scale is one company's documents: thousands to low millions of evidence rows per tenant.

## Decision

Store the graph in **four plain PostgreSQL tables** in the existing database (V12):

| Table | Holds |
|---|---|
| `graph_entity` | One node per tenant, type and normalized key. People link to `app_user` |
| `graph_alias` | Every name an entity was seen under, for search and resolution audits |
| `graph_edge` | Typed relationships from a closed list, one per source, type and target |
| `graph_evidence` | Why an edge exists: the document and passage, the kind of evidence, a snippet, a weight and a date |

A fifth table, `graph_document_state`, tracks processing per document (version, status, retries,
unresolved mentions). Every table has composite tenant foreign keys, like the rest of the schema.
Evidence references `document` with `ON DELETE CASCADE`.

**Permissions live on the evidence, not on the graph.** A read collects the relationships first,
then checks their evidence documents through `DocumentSearch` (the same SQL predicate as search)
and the late `canRead` check. A fact with no readable evidence doesn't exist for that user. So:
- revoking access to a document hides what it supports immediately, with no reprocessing;
- deleting a document removes its evidence;
- cross-tenant reads are impossible, because every query is scoped to the token's tenant.

## Alternatives considered

- **Neo4j or another graph database.** Better for deep traversals and graph algorithms. But it
  means a second store to run, back up and secure, kept in sync with PostgreSQL. Permission
  filtering would also have to be rebuilt there or done by calling back into PostgreSQL for every
  query. M5's queries are one or two hops; this isn't worth it.
- **Apache AGE (openCypher in PostgreSQL).** Same database, but an extension not in our image,
  with its own query language and a much smaller ecosystem. Plain SQL joins answer our queries
  just as well.
- **Copying ACLs onto edges.** Faster filters, but every permission change would need a graph
  update, with a window where they disagree. This is the same reason chunks have no ACL copy
  (ADR 0005).

## Consequences

- Traversal is deliberately bounded: one hop for entity detail and expert search, two for related
  projects, with row limits. Anything like "shortest path between two people" would be expensive.
- Visibility costs one permission check per evidence document (capped at
  `teambrain.graph.max-evidence-documents` per request, strongest evidence first). Measured on
  the Kayzen dataset: expert search p50 20 ms, p95 154 ms.
- **Migration path:** if graph analytics or deep traversals become necessary, `graph_edge` and
  `graph_evidence` export directly to a graph database. PostgreSQL would stay the source of truth
  and the permission authority (evidence document ids would travel with the edges).
