# workers

Python workers that communicate with `apps/core` over Kafka. **Not implemented yet.**

Planned workers: parsing, embedding, reranking, sensitive-data detection, and
evaluation. Workers process content they are given and return results; they never
decide or change who can see a document.

See [docs/architecture/modules.md](../docs/architecture/modules.md#planned-python-workers).
