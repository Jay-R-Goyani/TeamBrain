-- The model that refused to embed a chunk (for example a provider 400 on odd input). The chunk
-- stays keyword-searchable and is skipped by the embedder until the model changes, so one bad
-- chunk can't block the chunks queued after it.
ALTER TABLE chunk ADD COLUMN embedding_rejected_by text;
