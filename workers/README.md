# workers

Python workers that communicate with `apps/core` over Kafka. **Not used yet.**

M4 decided to keep parsing and embedding inside the core app (Apache Tika in the `indexing`
module, embeddings through a provider interface that calls Ollama or an OpenAI-compatible
endpoint): one deployable, no extra queue protocol, and Tika covers the document formats
connectors produce. See [ADR 0005](../docs/adr/0005-indexing-search-answers.md).

Workers become worth it when a step needs Python-only tooling (e.g. layout-aware PDF parsing,
OCR, a local cross-encoder reranker) or independent scaling. They would consume the existing
`connector.changes` topic, write results back through the core API, and never decide who can
see a document.
