-- pgvector is only used by chunk.embedding for now. gen_random_uuid() is built in (PG13+).
CREATE EXTENSION IF NOT EXISTS vector;
