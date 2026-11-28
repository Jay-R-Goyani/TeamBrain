package com.teambrain.documents;

public enum WriteOutcome {
    /** first time we've seen this document */
    CREATED,
    /** content, ACL or metadata changed (or a deleted document came back) */
    UPDATED,
    /** content version unchanged, but a newer observation of its permissions differed */
    PERMISSIONS_UPDATED,
    /** marked deleted */
    DELETED,
    /** newer version, but nothing we store changed; no event */
    UNCHANGED,
    /** same or older version than what we have; ignored */
    STALE
}
