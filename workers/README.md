# workers

Python workers that work alongside `apps/core`: they consume core's Kafka events, call core's
internal API with their own Keycloak service account (client and role `teambrain-worker`), and never
decide who can see a document.

| Worker | Status | |
|---|---|---|
| [sensitive-data](sensitive-data/README.md) | **Implemented** | Consumes `connector.changes`, scans each changed document's indexed text for credentials and personal data, reports types/counts/passages to core; workspace admins see them under Admin → Overview |
| parsing, embedding | Not planned for now | M4 kept them in core: Apache Tika and an embeddings provider in the `indexing` module, one deployable, no extra queue protocol ([ADR 0005](../docs/adr/0005-indexing-search-answers.md)) |
| reranking, evaluation | Planned | |

A worker is worth it when a step needs Python-only tooling (layout-aware PDF parsing, OCR, a local
cross-encoder reranker, NLP-based detection) or scales independently of core. Conventions, from the
first one:

- uv project (`pyproject.toml`, `uv.lock`, `.python-version`), ruff, pytest; `make worker-test`.
- Settings from environment variables; `TEAMBRAIN_ENV_FILE` lets local runs read the repo's `.env`.
- Kafka offsets committed only after the work is reported (at-least-once), reports idempotent.
- JSON logs with ids and counts only, never document text.
- A Dockerfile, and a compose service under the `workers` profile so it doesn't start by default.
