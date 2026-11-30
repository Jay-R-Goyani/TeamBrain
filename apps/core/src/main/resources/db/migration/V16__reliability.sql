-- Reliability fixes: revivable tombstones, reconcile backoff, purge support.

-- A deletion whose source didn't say at which version (reconcile sweeps, connector removal, the
-- late permission check, Drive "removed") is a tombstone *without* a version of its own: it keeps
-- the version that was stored and sets this flag. A later write of that same version (or newer)
-- revives the document, e.g. after a connector is removed and added again, or after a sweep that
-- deleted something by mistake. Deletions that carry a version still reject versions <= theirs.
ALTER TABLE document ADD COLUMN deleted_unversioned boolean NOT NULL DEFAULT false;

-- Existing tombstones: before V16 an unknown-version deletion was stored as "stored version + 1",
-- and we can no longer tell those from deletions that carried a version. Treat every existing
-- tombstone as unversioned and step its version back by one, so the version the document had
-- when it was deleted can bring it back. This is safe: sources don't re-list items they deleted
-- (a deleted item is only listed again if it exists again at the source), a source that still
-- reports an item as deleted keeps re-deleting it, and the next reconcile sweep deletes anything
-- that isn't seen at the source. At worst a stale copy is visible until that next pass.
UPDATE document
SET deleted_unversioned = true,
    source_version = greatest(source_version - 1, 0)
WHERE deleted_at IS NOT NULL;

-- consecutive failed reconcile runs (all failures are counted in consecutive_failures): drives
-- the reconcile backoff and the restart of a pass that keeps failing
ALTER TABLE sync_cursor ADD COLUMN reconcile_failures integer NOT NULL DEFAULT 0;

-- daily purge of expired OAuth requests and old processed webhook events
CREATE INDEX oauth_state_expires_idx ON oauth_state (expires_at);
CREATE INDEX webhook_event_processed_idx ON webhook_event (processed_at) WHERE processed_at IS NOT NULL;
