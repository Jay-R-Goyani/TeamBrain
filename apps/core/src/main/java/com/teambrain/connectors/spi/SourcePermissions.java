package com.teambrain.connectors.spi;

import com.teambrain.permissions.Acl;

/**
 * Who may read one document according to its source, right now. {@code exists=false}: the
 * document is gone (or the connector can no longer see it). {@code complete=false}: the source
 * didn't let us read the permissions, so nobody may read it.
 */
public record SourcePermissions(boolean exists, Acl acl, boolean complete, String note) {

    public static SourcePermissions gone() {
        return new SourcePermissions(false, Acl.nobody(), true, null);
    }

    public static SourcePermissions of(SourceDocument doc) {
        if (doc == null) {
            return gone();
        }
        return new SourcePermissions(true, doc.permissionsComplete() ? doc.acl() : Acl.nobody(),
                doc.permissionsComplete(), doc.permissionNote());
    }
}
