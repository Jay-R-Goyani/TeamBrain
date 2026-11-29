-- Words that occur in each company's documents, so a misspelled query word ("levae") can also be
-- searched as the closest known word ("leave"). Used only inside search, never shown: every result
-- still goes through the readers' permission checks. Counts are approximate (re-indexing adds to them);
-- they only break ties between equally close words.
CREATE EXTENSION IF NOT EXISTS fuzzystrmatch;

CREATE TABLE search_word (
    tenant_id uuid NOT NULL REFERENCES tenant (id),
    word      text NOT NULL,
    documents integer NOT NULL DEFAULT 1,
    PRIMARY KEY (tenant_id, word)
);

CREATE INDEX search_word_length ON search_word (tenant_id, length(word));

INSERT INTO search_word (tenant_id, word, documents)
SELECT c.tenant_id, w.word, count(DISTINCT c.document_id)
FROM chunk c, regexp_split_to_table(lower(coalesce(c.heading, '') || ' ' || c.content), '[^[:alpha:]]+') AS w (word)
WHERE length(w.word) BETWEEN 4 AND 30
GROUP BY c.tenant_id, w.word;
