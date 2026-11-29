-- Every document whose passages were shown to the model for an answer, cited or not: an answer can
-- paraphrase a source it didn't cite, so all of them are re-checked whenever the answer is shown again.
ALTER TABLE conversation_message ADD COLUMN evidence_document_ids uuid[] NOT NULL DEFAULT '{}';
